/*
 *
 * Copyright 2026 Odysseus Data Services, Inc. (EPAM Systems company)
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Company: Odysseus Data Services, Inc.
 * Created: July 30, 2026
 *
 */

package com.odysseusinc.athena.api.v1.controller;

import com.odysseusinc.athena.exceptions.AlreadyExistException;
import com.odysseusinc.athena.exceptions.NotUniquieException;
import com.odysseusinc.athena.exceptions.IORuntimeException;
import com.odysseusinc.athena.exceptions.NotEmptyException;
import com.odysseusinc.athena.exceptions.NotExistException;
import com.odysseusinc.athena.exceptions.PermissionDeniedException;
import com.odysseusinc.athena.exceptions.ValidationException;
import com.odysseusinc.athena.exceptions.WrongFileFormatException;
import com.odysseusinc.athena.model.security.AthenaUser;
import com.odysseusinc.athena.util.JsonResult;
import jakarta.persistence.EntityNotFoundException;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.ClientAbortException;
import org.junit.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Every handler used to answer {@code HTTP 200}, so a client could not tell success
 * from failure, and the catch-all echoed {@code ex.getMessage()} to unauthenticated callers.
 * <p>
 * The response <em>body</em> is deliberately unchanged — only the status differs — because
 * AthenaUI reads {@code errorMessage} and {@code validatorErrors} off it.
 * <p>
 * JUnit 4 on purpose.
 */
public class ExceptionHandlingControllerTest {

    private final ExceptionHandlingController controller = new ExceptionHandlingController();

    /**
     * The most consequential one. {@code AccessDeniedException} was swallowed by the
     * {@code Exception} catch-all, so a {@code @Secured("ROLE_ADMIN")} denial reached the
     * caller as 200 — an authorization failure reported as success.
     */
    @Test
    public void accessDeniedIsForbiddenRatherThanSuccess() {

        ResponseEntity<JsonResult> response =
                controller.exceptionHandler(new AccessDeniedException("nope"));

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals(JsonResult.ErrorCode.PERMISSION_DENIED.getCode(),
                response.getBody().getErrorCode());
    }

    /** The catch-all must not hand internal detail to the caller. */
    @Test
    public void theCatchAllDoesNotLeakTheInternalMessage() {

        String internal = "ERROR: relation \"users\" does not exist at /opt/athena/secret";

        ResponseEntity<JsonResult> response =
                controller.exceptionHandler(new IllegalStateException(internal));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertFalse("the internal message must stay in the log, not the response",
                String.valueOf(response.getBody().getErrorMessage()).contains("does not exist"));
    }

    @Test
    public void permissionDeniedIsForbidden() {

        assertEquals(HttpStatus.FORBIDDEN,
                controller.exceptionHandler(new PermissionDeniedException()).getStatusCode());
    }

    @Test
    public void missingEntityIsNotFound() {

        assertEquals(HttpStatus.NOT_FOUND,
                controller.exceptionHandler(
                        new NotExistException("gone", AthenaUser.class)).getStatusCode());
    }

    @Test
    public void missingJpaProxyIsNotFoundWithoutExposingHibernateDetails() {

        ResponseEntity<JsonResult> response = controller.exceptionHandler(
                new EntityNotFoundException("No row for SecretEntity at internal_schema"));

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals("Requested entity does not exist", response.getBody().getErrorMessage());
    }

    @Test
    public void conflictsAreReportedAsConflict() {

        assertEquals(HttpStatus.CONFLICT,
                controller.exceptionHandler(new AlreadyExistException("dup")).getStatusCode());
        assertEquals(HttpStatus.CONFLICT,
                controller.exceptionHandler(new NotEmptyException("in use")).getStatusCode());
    }

    @Test
    public void badInputIsBadRequest() {

        ResponseEntity<JsonResult> validationResponse =
                controller.exceptionHandler(new ValidationException("Please provide the bundle name"));

        assertEquals(HttpStatus.BAD_REQUEST, validationResponse.getStatusCode());
        assertEquals(JsonResult.ErrorCode.VALIDATION_ERROR.getCode(),
                validationResponse.getBody().getErrorCode());
        assertEquals("Please provide the bundle name",
                validationResponse.getBody().getErrorMessage());
        assertEquals(HttpStatus.BAD_REQUEST,
                controller.exceptionHandler(new NotUniquieException("email", "invalid")).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                controller.exceptionHandler(
                        new WrongFileFormatException("file", "bad")).getStatusCode());
    }

    /** A non-numeric path/query parameter is malformed input, not an application failure. */
    @Test
    public void numericTypeMismatchIsBadRequest() {

        MethodArgumentTypeMismatchException exception = new MethodArgumentTypeMismatchException(
                "NaN", Long.class, "id", null, new NumberFormatException("NaN"));

        ResponseEntity<JsonResult> response = controller.exceptionHandler(exception);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals(JsonResult.ErrorCode.VALIDATION_ERROR.getCode(),
                response.getBody().getErrorCode());
        assertEquals("Invalid value for parameter 'id'", response.getBody().getErrorMessage());
    }

    @Test
    public void ioFailuresAreServerErrors() {

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR,
                controller.exceptionHandler(new IOException("disk")).getStatusCode());
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR,
                controller.exceptionHandler(new IORuntimeException("disk", new IOException()))
                        .getStatusCode());
    }

    /** A client disconnect can be wrapped by Jackson before it reaches controller advice. */
    @Test
    public void wrappedClientDisconnectDoesNotAttemptToWriteAnotherResponse() {

        HttpMessageNotWritableException exception = new HttpMessageNotWritableException(
                "Could not write JSON",
                new AsyncRequestNotUsableException("ServletOutputStream failed to write"));

        assertNull(controller.exceptionHandler(exception));
    }

    @Test
    public void tomcatAbortDoesNotStartAnotherResponse() {

        ClientAbortException abort = new ClientAbortException(new IOException("Broken pipe"));
        assertNull(controller.exceptionHandler(abort));
        assertNull(controller.exceptionHandler(new IORuntimeException("download", abort)));
        assertNull(controller.exceptionHandler(new HttpMessageNotWritableException(
                "Could not write JSON", new IOException("write failed", abort))));
    }

    @RestController
    static class InterruptedDownload {
        @GetMapping("/test-download")
        void download(HttpServletResponse response) throws IOException {
            response.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
            response.setContentType("application/zip");
            response.getOutputStream().write(new byte[]{1, 2, 3});
            response.flushBuffer();
            throw new ClientAbortException(new IOException("Broken pipe"));
        }
    }

    @Test
    public void abortedRangeResponseKeepsItsStatusAndPartialBody() throws Exception {
        MockMvcBuilders.standaloneSetup(new InterruptedDownload())
                .setControllerAdvice(controller).build()
                .perform(get("/test-download"))
                .andExpect(status().isPartialContent())
                .andExpect(result -> assertTrue(result.getResolvedException() instanceof ClientAbortException))
                .andExpect(content().bytes(new byte[]{1, 2, 3}));
    }

    @Test
    public void unrelatedBrokenPipeIsStillAServerError() {

        // A downstream service can close its socket while the client is still connected.
        assertNoLeak(controller.exceptionHandler(new IOException("Broken pipe")), "Broken pipe");
    }

    /** Real JSON conversion defects must not be hidden as routine client disconnects. */
    @Test
    public void genuineMessageConversionFailureRemainsAServerError() {

        HttpMessageNotWritableException exception = new HttpMessageNotWritableException(
                "Could not serialize response", new IllegalStateException("bad mapping"));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR,
                controller.exceptionHandler(exception).getStatusCode());
    }

    /** Mail and I/O failures must not hand paths or SMTP responses to the caller. */
    @Test
    public void ioAndMailFailuresDoNotLeakTheInternalMessage() {

        String path = "/opt/athena/files/archive.zip (No such file or directory)";
        String smtp = "550 relay denied by smtp.internal.example";

        assertNoLeak(controller.exceptionHandler(new IOException(path)), "/opt/athena");
        assertNoLeak(controller.exceptionHandler(new IORuntimeException(path, new IOException())), "/opt/athena");
        assertNoLeak(controller.exceptionHandler(new jakarta.mail.MessagingException(smtp)), "smtp.internal");
        assertNoLeak(controller.exceptionHandler(new org.springframework.mail.MailSendException(smtp)), "smtp.internal");
    }

    private static void assertNoLeak(ResponseEntity<JsonResult> response, String internal) {

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertFalse("the internal message must stay in the log, not the response",
                String.valueOf(response.getBody().getErrorMessage()).contains(internal));
    }

    /** A missing static resource is a normal 404, not an application failure. */
    @Test
    public void missingStaticResourceIsNotFoundRatherThanServerError() {

        ResponseEntity<?> response = controller.exceptionHandler(
                new NoResourceFoundException(HttpMethod.GET, "/robots.txt", "robots.txt"));

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    /**
     * The body shape AthenaUI depends on must survive: it reads {@code errorMessage} and
     * {@code validatorErrors} off the error, and a field error drives redux-form.
     */
    @Test
    public void validationFailuresStillCarryTheFieldErrorsTheUiNeeds() {

        ResponseEntity<JsonResult> response =
                controller.exceptionHandler(new NotUniquieException("email", "already taken"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("already taken", response.getBody().getValidatorErrors().get("email"));
    }
}
