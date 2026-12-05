package com.odysseusinc.athena.security.hmac;

import jakarta.servlet.http.HttpServletResponse;
import com.odysseusinc.athena.config.WebSecurityConfig;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.test.util.ReflectionTestUtils;

import static com.odysseusinc.athena.security.hmac.HmacVerifyingFilter.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SignedBodyLimitTest {
    private final ApiClients clients = mock(ApiClients.class);
    private final HmacVerifyingFilter filter = new HmacVerifyingFilter();

    @BeforeEach
    void configure() {
        ReflectionTestUtils.setField(filter, "clients", clients);
        var requests = mock(SignedRequestStore.class);
        ReflectionTestUtils.setField(filter, "requests", requests);
        when(requests.claim(anyString(), any(), any(), any())).thenReturn(true);
        when(clients.getTimeTolerance()).thenReturn(Duration.ofMinutes(1));
        when(clients.getMaxSignedBodyBytes()).thenReturn(4);
        when(clients.getSignatureVerifier("test")).thenReturn((factors, signature) -> true);
        when(clients.getSignatureVerifier("unknown"))
                .thenThrow(new AuthenticationCredentialsNotFoundException("unknown"));
    }

    private MockHttpServletRequest request() {
        var request = new MockHttpServletRequest("PUT", "/api/s2s/test");
        request.addHeader(HEADER_CLIENT_ID, "test");
        request.addHeader(HEADER_REQUEST_ID, java.util.UUID.randomUUID().toString());
        request.addHeader("X-Athena-Auth", "Bearer fixture");
        request.addHeader(HEADER_NONCE, Instant.now().toString());
        request.addHeader(HEADER_HMAC, "AQ==");
        return spy(request);
    }

    private void expectRejection(MockHttpServletRequest request, int status) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("Rejected request reached the handler"));
        assertEquals(status, response.getStatus());
    }

    @Test
    void rejectsInvalidSigningHeadersWithoutOpeningBody() throws Exception {
        for (String header : new String[]{HEADER_CLIENT_ID, HEADER_NONCE, HEADER_HMAC, HEADER_REQUEST_ID, "X-Athena-Auth"}) {
            var missing = request();
            missing.removeHeader(header);
            expectRejection(missing, 403);
            verify(missing, never()).getInputStream();

            var duplicate = request();
            duplicate.addHeader(header, duplicate.getHeader(header));
            expectRejection(duplicate, 403);
            verify(duplicate, never()).getInputStream();
        }
        for (String[] invalid : new String[][]{
                {HEADER_CLIENT_ID, "unknown"}, {HEADER_NONCE, Instant.EPOCH.toString()},
                {HEADER_NONCE, "invalid"}, {HEADER_HMAC, " "}, {HEADER_HMAC, "invalid!"}}) {
            var request = request();
            request.removeHeader(invalid[0]);
            request.addHeader(invalid[0], invalid[1]);
            expectRejection(request, 403);
            verify(request, never()).getInputStream();
        }
    }

    @Test
    void rejectsDeclaredExcessWithoutOpeningBody() throws Exception {
        var request = request();
        doReturn(5L).when(request).getContentLengthLong();
        expectRejection(request, 413);
        verify(request, never()).getInputStream();
    }

    @Test
    void stopsAfterReadingOneByteOverLimit() throws Exception {
        var request = request();
        request.setContent(new byte[8]);
        var stream = request.getInputStream();
        doReturn(stream).when(request).getInputStream();
        doReturn(-1L).when(request).getContentLengthLong();
        expectRejection(request, 413);
        assertEquals(3, stream.readAllBytes().length);
    }

    @Test
    void formParserLeavesS2sPutBodyForSignatureVerification() throws Exception {
        var request = new MockHttpServletRequest("PUT", "/api/s2s/vocabularies/restore/1");
        request.setContentType("application/x-www-form-urlencoded");
        byte[] body = {'a', '=', 'b'};
        request.setContent(body);
        var response = new MockHttpServletResponse();
        new WebSecurityConfig().formContentFilter().doFilter(request, response, (req, res) -> {
            assertArrayEquals(body, req.getInputStream().readAllBytes());
            ((HttpServletResponse) res).setStatus(204);
        });
        assertEquals(204, response.getStatus());
    }

    @Test
    void replaysExactLimitBodyForTheHandler() throws Exception {
        var request = request();
        byte[] body = {0, 1, 2, 3};
        request.setContent(body);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            assertEquals(true, req.getAttribute(ATTRIBUTE_HMAC_VALID));
            assertArrayEquals(body, req.getInputStream().readAllBytes());
            ((HttpServletResponse) res).setStatus(204);
        });
        assertEquals(204, response.getStatus());
    }
}
