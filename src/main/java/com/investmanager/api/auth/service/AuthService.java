package com.investmanager.api.auth.service;

import com.investmanager.api.auth.dto.LoginRequest;
import com.investmanager.api.auth.dto.LoginResponse;
import com.investmanager.api.auth.exception.InvalidCredentialsException;
import com.investmanager.api.user.entity.User;
import com.investmanager.api.user.repository.UserRepository;
import com.investmanager.api.auth.security.JwtService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(UserRepository userRepository,
                       PasswordEncoder passwordEncoder,
                       JwtService jwtService) {

        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    public LoginResponse login(LoginRequest request) {

        User user = userRepository.findByNormalizedEmail(request.email().trim().toLowerCase(java.util.Locale.ROOT)).orElse(null);
        // Keep a BCrypt comparison on unknown accounts as well.
        String hash = user == null || user.getPassword() == null
                ? "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy" : user.getPassword();

        if (!passwordEncoder.matches(
                request.password(),
                hash) || user == null || user.getPassword() == null) {

            throw new InvalidCredentialsException();
        }

        if (!user.isEmailVerified()) throw new com.investmanager.api.auth.lifecycle.AccountException(
                403, "Confirme seu e-mail antes de entrar. Você pode solicitar um novo link de confirmação.");

        String token = jwtService.generateToken(user);

        return new LoginResponse(token);
    }
}
