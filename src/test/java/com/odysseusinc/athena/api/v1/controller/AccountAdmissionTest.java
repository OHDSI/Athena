package com.odysseusinc.athena.api.v1.controller;

import com.odysseusinc.athena.service.registration.AccountEmailQueue;
import com.odysseusinc.athena.service.registration.PasswordRecoveryService;
import com.odysseusinc.athena.service.registration.RegistrationService;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AccountAdmissionTest {
    @Test void unsupportedAddressesCannotRequestOrRedeemResetLinks() throws Exception {
        var queue = mock(AccountEmailQueue.class);
        var recovery = mock(PasswordRecoveryService.class);
        var limits = mock(AccountRequestLimits.class);
        var mvc = MockMvcBuilders.standaloneSetup(new LocalPasswordController(recovery, queue, limits))
                .setControllerAdvice(new ExceptionHandlingController()).build();
        for (String path : new String[]{"remind-password", "reset-password"}) {
            mvc.perform(post("/api/v1/users/" + path).contentType("application/json").content("""
                    {"email":"tést@example.org","token":"fake","password":"Password-123"}
                    """)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(queue, recovery, limits);
    }

    @Test void reminderQueueFailureReturnsTheSameAcknowledgementAsAnUnknownEmail() throws Exception {
        var queue = mock(AccountEmailQueue.class);
        var limits = mock(AccountRequestLimits.class);
        when(limits.allowReminder(anyString(), anyString())).thenReturn(true);
        String known = "known@example.org";
        doThrow(new DataIntegrityViolationException("queue write failed")).when(queue).enqueueReset(known);
        var mvc = MockMvcBuilders.standaloneSetup(new LocalPasswordController(mock(PasswordRecoveryService.class), queue, limits))
                .setControllerAdvice(new ExceptionHandlingController()).build();
        assertEquals(remind(mvc, "unknown@example.org"), remind(mvc, known));
        verify(queue).enqueueReset(known);
    }

    private String remind(MockMvc mvc, String email) throws Exception {
        return mvc.perform(post("/api/v1/users/remind-password").contentType("application/json")
                        .content("{\"email\":\"" + email + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.errorCode").value(0))
                .andReturn().getResponse().getContentAsString();
    }

    @Test void limitedConfirmationDoesNotConsumeTheToken() throws Exception {
        var registration = mock(RegistrationService.class);
        var limits = mock(AccountRequestLimits.class);
        when(limits.confirmationDelay("127.0.0.1")).thenReturn(30);
        var mvc = MockMvcBuilders.standaloneSetup(new RegistrationController(registration, limits)).build();
        mvc.perform(post("/api/v1/users/confirm-email").contentType("application/json")
                        .content("{\"token\":\"test-token\"}"))
                .andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "30"));
        verifyNoInteractions(registration);
    }

    @Test void rejectUnreadableOrUnsupportedBodiesBeforeEnqueueing() throws Exception {
        var queue = mock(AccountEmailQueue.class);
        var limits = mock(AccountRequestLimits.class);
        var mvc = MockMvcBuilders.standaloneSetup(new LocalPasswordController(mock(PasswordRecoveryService.class), queue, limits))
                .setControllerAdvice(new ExceptionHandlingController()).build();
        String path = "/api/v1/users/remind-password";
        mvc.perform(post(path).contentType("application/json").content("{"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorMessage").value("Malformed request"));
        mvc.perform(post(path).contentType("text/plain").content("secret"))
                .andExpect(status().isUnsupportedMediaType());
        verifyNoInteractions(queue, limits);
    }
}
