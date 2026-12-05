package com.odysseusinc.athena.security.hmac;

import com.google.common.collect.ImmutableList;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.stereotype.Service;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAmount;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Enumeration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;

@Slf4j
@Service
public class HmacVerifyingFilter extends OncePerRequestFilter {

    public static final String ATTRIBUTE_HMAC_VALID = "HMAC_VALID";

    public static final List<String> METHODS = ImmutableList.of("GET", "HEAD", "POST", "PUT", "DELETE");

    public static final String HEADER_CLIENT_ID = "X-Athena-Client-Id";
    public static final String HEADER_HMAC = "X-Athena-Hmac";
    public static final String HEADER_NONCE = "X-Athena-Nonce";

    public static final String HEADER_REQUEST_ID = "X-Athena-Request-Id";

    @Autowired
    private ApiClients clients;

    @Autowired
    private SignedRequestStore requests;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain) throws ServletException, IOException {
        String method = request.getMethod();
        String nonce;
        String clientId;
        String auth;
        String contentType;
        UUID requestId;
        byte[] signature;
        BiFunction<List<byte[]>, byte[], Boolean> verifier;
        try {
            clientId = requiredHeader(request, HEADER_CLIENT_ID);
            nonce = verifyNonce(request);
            requestId = parseRequestId(requiredHeader(request, HEADER_REQUEST_ID));
            auth = requiredHeader(request, "X-Athena-Auth");
            contentType = singleHeader(request, "Content-Type");
            signature = decodeSignature(requiredHeader(request, HEADER_HMAC));
            verifier = clients.getSignatureVerifier(clientId);
        } catch (AuthenticationException ex) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return;
        }

        if (!METHODS.contains(method)) {
            response.setHeader("Allow", String.join(", ", METHODS));
            response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
            return;
        }

        int limit = clients.getMaxSignedBodyBytes();
        if (request.getContentLengthLong() > limit) {
            response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            return;
        }
        byte[] payload = request.getInputStream().readNBytes(limit + 1);
        if (payload.length > limit) {
            response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            return;
        }

        // Fixed order and explicit byte lengths keep adjacent URI, query and body fields distinct.
        List<byte[]> factors = new ArrayList<>();
        for (String field : List.of("Athena-S2S-v2", clientId, method, request.getRequestURI(),
                Objects.toString(request.getQueryString(), ""), nonce, requestId.toString(), auth,
                Objects.toString(contentType, ""))) {
            addField(factors, field.getBytes(StandardCharsets.UTF_8));
        }
        addField(factors, payload);
        if (!verifier.apply(factors, signature)
                || !requests.claim(clientId, requestId, Instant.parse(nonce), clients.getTimeTolerance())) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        HttpServletRequest verifiedRequest = new CachedPayloadRequestWrapper(request, payload);
        verifiedRequest.setAttribute(ATTRIBUTE_HMAC_VALID, true);
        filterChain.doFilter(verifiedRequest, response);
    }

    private static void addField(List<byte[]> factors, byte[] bytes) {
        factors.add(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        factors.add(bytes);
    }

    private static UUID parseRequestId(String text) {
        try {
            UUID id = UUID.fromString(text);
            if (id.toString().equals(text)) {
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            // Reject malformed and noncanonical UUIDs alike.
        }
        throw new BadCredentialsException("Invalid request ID");
    }

    private static String requiredHeader(HttpServletRequest request, String name) {
        String value = singleHeader(request, name);
        if (value == null || value.isBlank()) {
            throw new BadCredentialsException("Missing " + name);
        }
        return value;
    }

    private static String singleHeader(HttpServletRequest request, String name) {
        Enumeration<String> values = request.getHeaders(name);
        if (!values.hasMoreElements()) return null;
        String value = values.nextElement();
        if (values.hasMoreElements()) {
            throw new BadCredentialsException("Duplicate " + name);
        }
        return value;
    }

    private static byte[] decodeSignature(String header) {
        try {
            return Base64.getDecoder().decode(header);
        } catch (IllegalArgumentException ex) {
            throw new BadCredentialsException("Invalid signature header", ex);
        }
    }

    private String verifyNonce(HttpServletRequest request) {
        Instant now = Instant.now();
        String nonce = requiredHeader(request, HEADER_NONCE);
        try {
            Instant parse = Instant.parse(nonce);
            TemporalAmount tolerance = clients.getTimeTolerance();
            // Reject a nonce that is too far in EITHER direction. This used to be an
            // '&&', which cannot be satisfied — a nonce cannot be both in the future
            // and in the past — so the window was never enforced and any signed
            // request could be replayed indefinitely.
            boolean tooFarAhead = parse.isAfter(now.plus(tolerance));
            boolean tooFarBehind = parse.isBefore(now.minus(tolerance));
            if (tooFarAhead || tooFarBehind) {
                log.info("NONCE {} is too far from current time {}, possible replay attack or remote system clock desync", nonce, now);
                throw new BadCredentialsException("Invalid nonce [" + nonce + "]");
            }
            return nonce;
        } catch (DateTimeParseException e) {
            log.info("Unparseable nonce [{}], must be an ISO-8601 instant within tolerance of [{}]", nonce, now);
            throw new BadCredentialsException("Unparseable nonce [" + nonce + "]");
        }
    }


}
