package com.odysseusinc.athena.service.impl;

import com.odysseusinc.athena.model.athena.DownloadBundle;
import com.odysseusinc.athena.service.DownloadBundleService.BundleType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;

@Slf4j
@Component
class BundleCacheKey {
    // Change the format revision whenever the export contract changes.
    private static final String FORMAT = "full-v5-1";
    private final JdbcClient db;
    private final Path helper;
    private final String revision;
    private final String separator;
    private final boolean enabled;

    BundleCacheKey(@Qualifier("dataSourceAthenaV5") DataSource source,
                   @Value("${cpt4.dir.v5}") String helper,
                   @Value("${bundle.cache.revision:1}") String revision,
                   @Value("${csv.separator:;}") String separator,
                   @Value("${bundle.cache.enabled:true}") boolean enabled) {
        this.db = JdbcClient.create(source);
        this.helper = Path.of(helper);
        this.revision = revision;
        this.separator = separator;
        this.enabled = enabled;
    }

    boolean enabled() {
        return enabled;
    }

    Optional<String> resolve(DownloadBundle bundle, BundleType type, List<Integer> ids, List<?> resolved) {
        if (!enabled || type != BundleType.V5 || bundle.getVocabularyVersion() == null
                || resolved.isEmpty() || resolved.stream().anyMatch(Objects::isNull)) {
            return Optional.empty();
        }
        try {
            MessageDigest hash = sha256();
            try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), hash))) {
                out.writeUTF(FORMAT);
                out.writeUTF(revision);
                out.writeUTF(separator);
                out.writeInt(bundle.getVocabularyVersion());
                out.writeUTF(String.valueOf(bundle.getReleaseVersion()));
                out.writeUTF(new TreeSet<>(ids).toString());
                List<String> codes = resolved.stream().map(String.class::cast).distinct().sorted().toList();
                out.writeInt(codes.size());
                for (String id : codes) {
                    out.writeUTF(id);
                }
                byte[] source = sourceRevision().getBytes(StandardCharsets.UTF_8);
                out.writeInt(source.length);
                out.write(source);
                out.writeBoolean(bundle.isCpt4());
                if (bundle.isCpt4()) {
                    // The embedded reference changes when another CPT4 concept expires.
                    out.writeUTF(db.sql("""
                            SELECT coalesce(max(valid_end_date)::text, '')
                            FROM concept WHERE vocabulary_id = 'CPT4' AND valid_end_date <= now()
                            """).query(String.class).single());
                    includeHelper(out);
                }
            }
            return Optional.of(HexFormat.of().formatHex(hash.digest()));
        } catch (IOException | RuntimeException e) {
            log.warn("Cannot fingerprint v5 export inputs, bypassing ZIP cache", e);
            return Optional.empty();
        }
    }

    private String sourceRevision() {
        // Detect a database swap, table reload, optional table change or republished vocabulary.
        return db.sql("""
                SELECT json_build_array(current_database(),
                    (SELECT json_agg(json_build_array(v.vocabulary_id, v.vocabulary_version, v.xmin::text)
                                     ORDER BY v.vocabulary_id) FROM vocabulary v),
                    (SELECT json_agg(pg_relation_filenode(to_regclass(name)) ORDER BY name)
                       FROM unnest(ARRAY['concept', 'concept_relationship', 'concept_ancestor',
                        'concept_synonym', 'concept_class', 'domain', 'drug_strength', 'relationship',
                        'vocabulary', 'pack_content', 'concept_metadata', 'concept_relationship_metadata']) t(name))
                )::text
                """).query(String.class).single();
    }

    private void includeHelper(DataOutputStream out) throws IOException {
        if (!Files.isRegularFile(helper.resolve("cpt4.jar"))) {
            throw new IOException("Missing CPT4 utility");
        }
        try (var paths = Files.walk(helper)) {
            for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
                out.writeUTF(helper.relativize(path).toString());
                out.writeLong(Files.size(path));
                Files.copy(path, out);
            }
        }
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
