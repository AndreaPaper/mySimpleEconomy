package com.spesetracker.controller;

import com.spesetracker.dto.auth.AuthResponse;
import com.spesetracker.dto.auth.LoginRequest;
import com.spesetracker.dto.auth.RegisterRequest;
import com.spesetracker.security.UserPrincipal;
import com.spesetracker.service.AuthService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public AuthResponse register(@Valid @RequestBody RegisterRequest request) {
        return authService.register(request);
    }

    @PostMapping("/login")
    public AuthResponse login(@Valid @RequestBody LoginRequest request) {
        return authService.login(request);
    }

    // Scambia un token ancora valido con uno nuovo, di durata piena. Il frontend lo chiama
    // a ogni apertura: cosi' la scadenza si sposta in avanti finche' l'app viene usata.
    @PostMapping("/refresh")
    public AuthResponse refresh(@AuthenticationPrincipal UserPrincipal principal) {
        return authService.refresh(principal);
    }
}
