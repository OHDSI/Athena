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
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAmount;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Enumeration;
import java.util.List;
import java.util.function.BiFunction;

@Slf4j
@Service
public class HmacVerifyingFilter extends OncePerRequestFilter {

    public static final String ATTRIBUTE_HMAC_VALID = "HMAC_VALID";

    public static final List<String> METHODS = ImmutableList.of("GET", "HEAD", "POST", "PUT", "DELETE");
    public static final List<String> BODY_METHODS = ImmutableList.of("POST", "PUT");

    public static final String HEADER_CLIENT_ID = "X-Athena-Client-Id";
    public static final String HEADER_HMAC = "X-Athena-Hmac";
    public static final String HEADER_NONCE = "X-Athena-Nonce";

    @Autowired
    private ApiClients clients;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain) throws ServletException, IOException {
        String method = request.getMethod();
        String nonce;
        byte[] signature;
        BiFunction<List<byte[]>, byte[], Boolean> verifier;
        try {
            String clientId = requiredHeader(request, HEADER_CLIENT_ID);
            nonce = verifyNonce(request);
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

        List<byte[]> factors = new ArrayList<>();
        factors.add(method.getBytes(StandardCharsets.UTF_8));
        factors.add(request.getRequestURI().getBytes(StandardCharsets.UTF_8));
        if (request.getQueryString() != null) {
            factors.add(request.getQueryString().getBytes(StandardCharsets.UTF_8));
        }
        factors.add(nonce.getBytes(StandardCharsets.UTF_8));

        HttpServletRequest verifiedRequest = request;
        if (BODY_METHODS.contains(method)) {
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
            factors.add(payload);
            verifiedRequest = new CachedPayloadRequestWrapper(request, payload);
        }

        if (!verifier.apply(factors, signature)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        verifiedRequest.setAttribute(ATTRIBUTE_HMAC_VALID, true);
        filterChain.doFilter(verifiedRequest, response);
    }

    private static String requiredHeader(HttpServletRequest request, String name) {
        Enumeration<String> values = request.getHeaders(name);
        if (!values.hasMoreElements()) {
            throw new BadCredentialsException("Missing " + name);
        }
        String value = values.nextElement();
        if (value.isBlank() || values.hasMoreElements()) {
            throw new BadCredentialsException("Invalid " + name);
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
