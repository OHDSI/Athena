package com.odysseusinc.athena.api.v1.controller;

import com.odysseusinc.athena.service.ConceptService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConceptGraphDepthTest {
    @Test void onlySupportedDepthsReachTheService() throws Exception {
        var service = mock(ConceptService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new ConceptController(service, null, null)).build();
        String path = "/api/v1/concepts/1/relations";
        for (String invalid : new String[]{"-1", "0", "11", "2147483647"}) {
            mvc.perform(get(path).param("depth", invalid)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(service);
        mvc.perform(get(path).param("depth", "1")).andExpect(status().isOk());
        mvc.perform(get(path)).andExpect(status().isOk());
        verify(service).getRelations(1L, 1);
        verify(service).getRelations(1L, 10);
    }
}
