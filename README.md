# Athena

Athena is the OHDSI vocabulary distribution service: it lets users search the standardised vocabularies
(concepts, synonyms, relationships) and download them as versioned CDM v5 bundles.

This repository is the back end - a Spring Boot application that serves both the REST API and
the compiled front end. The UI lives in [OHDSI/AthenaUI](https://github.com/OHDSI/AthenaUI)
and is included here as the `ui` submodule, built from source during packaging.

| | |
|---|---|
| Runtime | Java 25, Spring Boot 4.1 |
| Build | Maven |
| Search | Apache Solr (core `concepts`) |
| Storage | PostgreSQL |
| Auth | Athena email and password |

---

## Getting started

### Prerequisites

- JDK 25 or later
- Docker - the test suite starts PostgreSQL containers, and it is the easiest way to run the
  services locally
- PostgreSQL with four databases: `athena_db`, `athena_cdm_v4_5`, `athena_cdm_v5` (port 5432)
  and `athena_cdm_v5_history` (port 5433). Flyway creates every schema on first start, so they
  only need to exist and be empty.
- Apache Solr 10.1.0 with a standalone `concepts` core. The complete configset lives in
  `src/main/resources/solr10`. Follow the [index build and verification guide](tools/solr/README.md)
  to create the core and load a vocabulary snapshot.

### Build and run

Set `SALT` before starting Athena. For local development, generate a signing secret once
with `openssl rand -base64 32` and store it in your local secret configuration. Reuse it
across restarts and across replicas that must accept the same tokens.

```bash
# Full build: compiles the UI submodule and packages it into the jar
git submodule update --init
mvn package
java -jar target/athena.jar

# Back end only, skipping the front-end build
mvn package -PskipUi

# Run from source
mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

The application listens on **http://localhost:3010** and serves the UI and the API together.
When working on the front end, run AthenaUI's dev server instead - it proxies `/api` and
`/auth/*` here.

Use `-PskipUi` whenever you only want the API: without it the build runs `npm ci && npm run
build` in `ui/`, which is slow and pointless if the front end is being served elsewhere.

### Configuration

Profiles live in `properties/{dev,qa,prod,test}/`; the selected one is copied into the jar at
build time. `dev` is the default. The settings worth knowing are the four datasources
(`spring.datasource-db`, `-v4`, `-v5`, `-v5-history`), `athena.solrServerUrl`, and the public Athena URL.

Every packaged profile requires a signing secret at runtime. Integration tests supply their own
temporary secret. QA and production also support the following environment settings.

| Variable | Purpose |
|---|---|
| `SALT` | Signing secret for issued tokens. At least 32 bytes; startup fails otherwise. |
| `ATHENA_S2S_MAX_BODY_BYTES` | Maximum signed request body size on `/api/s2s/**`, in bytes. Defaults to 1 MiB (1048576). Oversized bodies receive HTTP 413, including chunked requests. |
| `ATHENA_TOKEN_SECRET` | Shared secret for the API token header. |
| `ATHENA_URL` | Public base URL for links in account emails. |
| `ATHENA_V5_HISTORY_DB_PASSWORD` | Password for the `-v5-history` datasource. |
| `ATHENA_SOLR_URL` | Solr base URL. Defaults to `http://localhost:8984/solr`. |

### Email delivery

By default, account mail uses the dedicated SMTP settings under `athena.ses` and
notifications use `spring.mail`. To send both via SES over HTTPS, set
`athena.ses.transport=https`, `athena.ses.from` (verified sender), and
`athena.ses.credentials-file` (a read-only AWS credentials file mounted outside
the application). Set `athena.ses.profile` (default `athena`) and `athena.ses.region`
(default `us-west-2`) for that sender. Disable any deployment override that loads
replacement mail classes. Verify both mail flows before directing traffic to the new build.

Use ASCII email addresses for registration, password recovery and ZIP sharing.
International domains can be entered in ASCII Punycode form. A permanent rejection
expires only the affected undelivered link, so a fresh request can be made. Temporary
account mail failures retry with the same link until expiry. Logs include only the
operation and a safe failure code. Provider acceptance does not confirm inbox delivery.

### Signing server-to-server requests

Deploy updated signers together with the Athena server. Every request to `/api/s2s/**`
uses the configured client's signature algorithm and key. Earlier concatenated-field signatures
are rejected. Browser sessions and emailed download links use separate authentication.

Sign these fields in order. Prefix **each** field (including empty ones) with its byte length
as a four-byte unsigned big-endian integer. Encode text fields as UTF-8.

1. Literal `Athena-S2S-v2`
2. `X-Athena-Client-Id`
3. HTTP method in uppercase
4. Raw request URI path as received by Athena
5. Raw query string without the leading question mark, or empty
6. `X-Athena-Nonce`, an ISO-8601 UTC timestamp
7. `X-Athena-Request-Id`, a fresh canonical lowercase UUID for each request
8. Entire `X-Athena-Auth` header including the `Bearer ` prefix
9. Entire `Content-Type` header (including parameters), or empty if absent
10. Exact body bytes, or zero bytes if absent

Base64-encode the signature into `X-Athena-Hmac`. Keep the request URI, query, headers and body
identical to the signed values through any proxy. Within the timestamp tolerance (one minute
by default), Athena admits each signed request ID once per client across all replicas. A repeated
request returns HTTP 403. After a network timeout, check the operation's outcome before signing a
new mutation.

### Account sign-in

Each Athena replica uses the Athena database to enforce the following fixed-window limits.
All sign-in attempts count. A throttled registration, sign-in or reset submission returns HTTP 429 with
`Retry-After` in seconds. Reminder requests return the same acknowledgement for unknown
addresses, active links, and throttled requests. While a 30-minute link is active,
requesting another email preserves the first link and its original expiry.

| Spring property | Default |
|---|---:|
| `athena.auth.limits.window-seconds` | 900 |
| `athena.auth.limits.registrations-per-email` | 5 |
| `athena.auth.limits.registrations-per-ip` | 30 |
| `athena.auth.limits.login-per-email` | 10 |
| `athena.auth.limits.login-per-ip` | 100 |
| `athena.auth.limits.reminders-per-email` | 5 |
| `athena.auth.limits.reminders-per-ip` | 30 |
| `athena.auth.limits.resets-per-ip` | 60 |

Set the same positive values on each replica. Each per-email limit applies to a (resolved client IP, case-folded email) pair. IP limits use the servlet's resolved client address. With forwarded headers enabled,
restrict backend access to the trusted ingress and configure it to overwrite incoming
forwarding headers with the verified client address.

### Account emails through Amazon SES

Registration confirmation and local password recovery use an independent SMTP connection. Configure the backend with `ATHENA_SES_USERNAME` and `ATHENA_SES_PASSWORD` (SES SMTP credentials for the endpoint's region), `ATHENA_SES_FROM` (a verified sender address), and the public HTTPS `athena.url` for links. The account mail sender defaults to `email-smtp.<region>.amazonaws.com` on port `587` and requires STARTTLS. Override the endpoint with `ATHENA_SES_HOST` and `ATHENA_SES_PORT` if needed. Supply credentials through deployment secrets.

Athena queues registration confirmations in the account-creation transaction and queues eligible password-reset emails before acknowledging the reminder. Confirmation links open an Athena page where the recipient confirms with a button. Opening or previewing the link leaves the account pending.
The response is the same for known, unknown and throttled addresses. Each replica polls for
pending mail every second (`athena.recovery.mail.poll-delay`) and sends through the account
SMTP connection outside the request and database transaction. A failed or interrupted delivery
becomes eligible again after a two-minute lease. Retries reuse the same link and stop at its
original expiry or when it is consumed. If SMTP accepts a message but Athena loses the
acknowledgement, a retry can deliver a second copy of that same link. All replicas use the
same existing `salt` secret to reconstruct pending links.

License and download notifications use the existing `spring.mail.*` settings. Configure SES credentials separately for registration and password recovery.

### Tests

```bash
mvn test          # requires a running Docker engine
```

The suite starts PostgreSQL and Solr 10.1.0 through Testcontainers. Tests must leave the working tree unmodified - CI enforces this.

---

## Vocabulary downloads

See [ZIP reuse and default bundle generation](wiki/bundle-cache.md) for the seven-day
cache, release handling, worker configuration and rollback instructions.

## Search behaviour

How a query string is interpreted. The authoritative implementation is
`ConceptSearchDTOToSolrQuery`.

Search runs across all concept fields, but `CONCEPT_NAME` and `CONCEPT_CODE` carry the highest
priority.

### Phrase search

Results are ordered by: full phrase match first, then concepts containing all the words, then
by how many of the searched words matched and how important each is (rarer words across the
corpus count for more).

For **Stroke Myocardial Infarction Gastrointestinal Bleeding**:

| Name | Why it ranks there |
|---|---|
| Stroke Myocardial Infarction Gastrointestinal Bleeding | full match |
| Gastrointestinal Bleeding Myocardial Infarction Stroke | all words |
| Stroke Myocardial Infarction Gastrointestinal Bleeding and Renal Dysfunction | 5 words |
| Stroke Myocardial Infarction Bleeding in Back | 4 words |
| Stroke Myocardial Infarction Renal Dysfunction and Nothing | 3 words |

### Exact search

Quotation marks force an exact match: the word must be present, and stemming is disabled, so it
must appear exactly as quoted. Case and the number of spaces between words are still ignored.

`"Stroke Myocardial Infarction Gastrointestinal Bleeding"` matches only names containing that
exact sequence. Quoting part of a query - `Stroke Myocardial Infarction "Gastrointestinal
Bleeding"` - makes only the quoted part mandatory.

### Special symbols

- Always treated as word separators: `/ \ | ? ! , ; .`
  `"Pooh.eats?honey!"` is equivalent to `"Pooh eats honey"`.
- Ignored only when they stand alone as a word: `+ - ( ) : ^ [ ] { } ~ * ? | & ;`
  ``"Pooh ` eats raspberries - honey"`` is equivalent to `"Pooh eats honey"`, but
  `"Pooh'eats raspberries-honey"` is not.
- Results that contain the symbol are returned before those that do not.

Quoting makes a special character mandatory: `[hip]` matches `[hip] fracture risk`,
`(hip fracture risk` and `hip fracture risk` alike, whereas `"[hip]"` matches only
`[hip] fracture risk`.

### Fuzzy matching

Typos and near-spellings still match. **Strok Myocardi8 Infarctiin Gastrointestinal Bleedi**
finds the same concepts as the correctly spelled phrase, ranked by similarity.

---

## Tuning the search query

Append `debug=true` to a search URL - for example
`https://<host>/search-terms/terms?debug=true` - to get an input field for the
boost object, a score column in the results, and the generated Solr request plus score
breakdown in the browser console (F12). Nothing is printed while the request and score are
unchanged.

Field weights are supplied as a boost object, grouped by how the term was matched - `phrase`,
`exactTerm`, `notExactTerm`, `asteriskTermBoosts`, and the `single*` variants that apply when
the query is a single term:

```json
{
    "notExactTerm": {
        "conceptNameText": 500,
        "conceptCodeText": 500,
        "conceptSynonymNameText": 200,
        "querySymbols": 10,
        "conceptCodeTextFuzzy": 50,
        "conceptNameTextFuzzy": 50,
        "conceptSynonymNameFuzzy": 20,
        "querySymbolsFuzzy": 1
    },
    "asteriskTermBoosts": {
        "conceptSynonymName": 40000,
        "conceptNameCi": 25000,
        "conceptNameText": 8000,
        "conceptCodeText": 10000,
        "conceptName": 60000,
        "conceptSynonymNameText": 5000,
        "conceptSynonymNameCi": 20000,
        "conceptCodeCi": 30000,
        "conceptCode": 80000
    },
    "phrase": {
        "conceptSynonymName": 40000,
        "conceptNameCi": 1000,
        "conceptName": 60000,
        "domainIdCi": 100,
        "conceptSynonymNameCi": 500,
        "conceptCodeCi": 10000,
        "conceptCode": 80000,
        "conceptClassIdCi": 100,
        "conceptId": 100000,
        "vocabularyIdCi": 100
    },
    "singleNotExactTermBoosts": {
        "conceptCodeText": 500,
        "conceptCodeTextFuzzy": 50
    },
    "exactTerm": {
        "conceptSynonymName": 40000,
        "conceptNameCi": 1000,
        "conceptName": 60000,
        "conceptSynonymNameCi": 500,
        "conceptCodeCi": 10000,
        "conceptCode": 80000,
        "conceptId": 100000,
        "querySymbols": 10
    },
    "singleExactTermBoosts": {
        "conceptCodeCi": 10000,
        "conceptCode": 80000
    },
    "singleAsteriskTermBoosts": {
        "conceptCodeText": 10000,
        "conceptCodeCi": 30000,
        "conceptCode": 80000
    }
}
```

### Generated query

Every query produces a phrase clause OR'd with per-term clauses. For the query string
`aspirin`:

```sql
( -- phrase
    concept_code:aspirin^80000 OR
    concept_name:aspirin^60000 OR
    concept_synonym_name:aspirin^40000 OR
    concept_code_ci:aspirin^10000 OR
    concept_name_ci:aspirin^1000 OR
    concept_synonym_name_ci:aspirin^500 OR
    concept_class_id_ci:aspirin^100 OR
    domain_id_ci:aspirin^100 OR
    vocabulary_id_ci:aspirin^100
)
OR
( -- single notExactTerm
    concept_code_text:aspirin^40000 OR
    concept_code_text:aspirin~0.7^30000
)
OR
( -- notExactTerm
    concept_code_text:aspirin^50 OR
    concept_code_text:aspirin~0.7^40 OR
    concept_name_text:aspirin^50 OR
    concept_name_text:aspirin~0.7^40 OR
    concept_synonym_name_text:aspirin^25 OR
    query_wo_symbols:aspirin^10
)
```

The variations follow from the rules above rather than from anything new:

- **`"aspirin"`** - the `notExactTerm` clauses are replaced by `exactTerm` ones over the
  non-`_text` fields, so no stemming or fuzzy variants apply.
- **`"45957786"`** - an all-digit query adds `concept_id` at `^100000`.
- **`aspirin paracetamol`** - one `notExactTerm` group per word, OR'd together.
- **`aspirin "paracetamol"`** - the quoted word becomes an `exactTerm` group that is `AND`ed
  with the unquoted word's `notExactTerm` group, making the quoted term mandatory.
- **`aspirin* ibupro*`** - each asterisked term becomes an `asteriskTermBoosts` prefix group,
  and the groups are `AND`ed.

Turn on `debug=true` to see the exact query for any input.
