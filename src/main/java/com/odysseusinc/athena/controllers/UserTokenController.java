package com.odysseusinc.athena.controllers;

import com.odysseusinc.athena.service.security.UserTokenService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;

/**
 * Manages the signed-in user's token for signed server-to-server requests.
 * Clients present it as {@code X-Athena-Auth: Bearer <user-token>}.
 */
@Slf4j
@RestController
public class UserTokenController {

    @Autowired
    private UserTokenService tokenService;

    @GetMapping("/api/v1/user-token")
    public ResponseEntity<String> get(Principal principal) {
        try {
            return ResponseEntity.ok(tokenService.getToken(principal));
        } catch (Exception e) {
            log.info(e.getMessage(), e);
            throw new RuntimeException(e);
        }
    }

    @DeleteMapping("/api/v1/user-token")
    public void delete(Principal principal) {
        try {
            tokenService.deleteToken(principal);
        } catch (Exception e) {
            log.info(e.getMessage(), e);
            throw new RuntimeException(e);
        }
    }
}
