package com.odysseusinc.athena.api.v1.controller;

import com.odysseusinc.athena.model.security.AthenaUser;
import com.odysseusinc.athena.service.DownloadBundleService;
import com.odysseusinc.athena.service.DownloadShareService;
import com.odysseusinc.athena.service.impl.UserService;
import java.security.Principal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ShareAdmissionTest {
    @Test void rejectsEntireInvalidListBeforeChangingExistingShares() throws Exception {
        var bundles = mock(DownloadBundleService.class);
        var shares = mock(DownloadShareService.class);
        var users = mock(UserService.class);
        var owner = mock(AthenaUser.class);
        Principal principal = () -> "owner";
        when(users.getUser(principal)).thenReturn(owner);
        var mvc = MockMvcBuilders.standaloneSetup(new VocabularyController(null, bundles, shares, users,
                null, null, null, null, null)).setControllerAdvice(new ExceptionHandlingController()).build();
        var path = "/api/v1/vocabularies/downloads/42/share";
        mvc.perform(post(path).principal(principal).contentType("application/json").content("""
                {"emailList":"valid@example.org,tést@example.org"}
                """)).andExpect(status().isBadRequest());
        verifyNoInteractions(users, bundles, shares);
        for (String value : List.of("test+tag@example.org", "")) {
            mvc.perform(post(path).principal(principal).contentType("application/json").content("""
                    {"emailList":"%s"}
                    """.formatted(value))).andExpect(status().isOk());
            verify(shares).change(42L, value.isEmpty() ? List.of() : List.of(value), owner);
        }
        verify(bundles, times(2)).checkBundleOwner(owner, 42L);
    }
}
