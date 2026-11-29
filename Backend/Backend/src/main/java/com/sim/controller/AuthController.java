package com.sim.controller;

import com.sim.model.*;
import com.sim.repository.AuditLogRepository;
import com.sim.repository.UserRepository;
import com.sim.service.AuthCodeService;
import com.sim.service.UIDGeneratorService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    @Autowired
    private UserRepository userRepository;
    
    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;
    
    @Autowired
    private UIDGeneratorService uidGeneratorService;
    
    @Autowired
    private AuthCodeService authCodeService;
    
    private static final int MAX_FAILED_ATTEMPTS = 5;
    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final long ATTEMPT_WINDOW_MS = 15 * 60 * 1000L; // 15 min
    private static final long LOCKOUT_DURATION_MS = 60 * 1000L; // 1 min

    private static final class AttemptRecord {
        int count;
        long expiresAt;
    }

    private final ConcurrentHashMap<String, AttemptRecord> attempts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lockout = new ConcurrentHashMap<>();

    private String resolveClientIp(HttpServletRequest request) {
        String ip = request != null ? request.getRemoteAddr() : null;
        return (ip == null || ip.isBlank()) ? "unknown" : ip;
    }

    private void evictExpired(long now) {
        lockout.entrySet().removeIf(entry -> now >= entry.getValue());
        attempts.entrySet().removeIf(entry -> now >= entry.getValue().expiresAt);
    }

    private boolean isRateLimited(String ip) {
        long now = System.currentTimeMillis();
        evictExpired(now);
        Long lockedUntil = lockout.get(ip);
        return lockedUntil != null && now < lockedUntil;
    }

    private void recordAttempt(String ip) {
        long now = System.currentTimeMillis();
        evictExpired(now);
        AttemptRecord record = attempts.compute(ip, (key, existing) -> {
            if (existing == null || now >= existing.expiresAt) {
                AttemptRecord fresh = new AttemptRecord();
                fresh.count = 1;
                fresh.expiresAt = now + ATTEMPT_WINDOW_MS;
                return fresh;
            }
            existing.count++;
            existing.expiresAt = now + ATTEMPT_WINDOW_MS;
            return existing;
        });
        if (record.count > MAX_FAILED_ATTEMPTS) {
            lockout.put(ip, now + LOCKOUT_DURATION_MS);
        }
    }

    @PostMapping("/signup")
    public ResponseEntity<?> signup(@RequestBody Map<String, String> payload, HttpServletRequest request) {
        String ip = resolveClientIp(request);
        if (isRateLimited(ip)) return ResponseEntity.status(429).body(Map.of("error", "Rate limit exceeded"));

        String username = payload.get("username");
        String password = payload.get("password");

        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            recordAttempt(ip);
            return ResponseEntity.badRequest().body(Map.of("error", "Username and password are required."));
        }

        if (password.length() < MIN_PASSWORD_LENGTH) {
            recordAttempt(ip);
            return ResponseEntity.badRequest().body(Map.of("error",
                    "Password must be at least " + MIN_PASSWORD_LENGTH + " characters long."));
        }

        if (userRepository.findByUsername(username).isPresent()) {
            recordAttempt(ip);
            return ResponseEntity.badRequest().body(Map.of("error", "Username already exists"));
        }

        User newUser = new User();
        newUser.setUsername(username);
        newUser.setPasswordHash(passwordEncoder.encode(password));
        newUser.setAccountType(AccountType.USER);
        newUser.setRole(Role.USER);
        newUser.setUid(uidGeneratorService.generateUniqueUID(AccountType.USER));
        newUser.setActive(true);
        newUser.setCreatedAt(Instant.now());

        userRepository.save(newUser);
        auditLogRepository.save(new AuditLog("USER_REGISTERED", newUser.getId(), newUser.getId(), "Self registered"));

        Map<String, Object> signupResp = new HashMap<>();
        signupResp.put("success", true);
        signupResp.put("id", newUser.getId());
        signupResp.put("userId", newUser.getId());
        signupResp.put("assignedUid", newUser.getUid());
        signupResp.put("uid", newUser.getUid());
        signupResp.put("user", buildUserPayload(newUser));

        return ResponseEntity.ok(signupResp);
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody Map<String, String> payload, HttpServletRequest request) {
        String ip = resolveClientIp(request);
        if (isRateLimited(ip)) return ResponseEntity.status(429).body(Map.of("error", "Rate limit exceeded"));

        String username = payload.get("username");
        String password = payload.get("password");
        String uid = payload.get("uid");

        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Username and password are required."));
        }

        Optional<User> userOpt = userRepository.findByUsername(username);
        if (userOpt.isEmpty()) {
            recordAttempt(ip);
            return genericAuthError();
        }

        User user = userOpt.get();

        if (!passwordEncoder.matches(password, user.getPasswordHash())) {
            recordAttempt(ip);
            return genericAuthError();
        }

        if (uid != null && !uid.isBlank() && !uid.equals(user.getUid())) {
            recordAttempt(ip);
            return genericAuthError();
        }

        if (!user.isActive()) {
            recordAttempt(ip);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Account is deactivated."));
        }

        // Success
        attempts.remove(ip);
        lockout.remove(ip);
        user.setLastLoginAt(Instant.now());
        userRepository.save(user);
        auditLogRepository.save(new AuditLog("LOGIN_SUCCESS", user.getId(), user.getId(), ""));

        boolean hadExistingSession = request.getSession(false) != null;
        HttpSession session = request.getSession(true);
        if (hadExistingSession) {
            request.changeSessionId();
        }
        session.setAttribute("USER_ID", user.getId());

        Map<String, Object> resp = new HashMap<>();
        resp.put("success", true);
        resp.put("id", user.getId());
        resp.put("userId", user.getId());
        resp.put("uid", user.getUid());
        resp.put("mustChangePassword", user.isMustChangePassword());
        resp.put("user", buildUserPayload(user));
        
        return ResponseEntity.ok(resp);
    }
    
    @GetMapping("/me")
    public ResponseEntity<?> me(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null && session.getAttribute("USER_ID") != null) {
            String userId = (String) session.getAttribute("USER_ID");
            Optional<User> userOpt = userRepository.findById(userId).filter(User::isActive);
            if(userOpt.isPresent()) {
                User user = userOpt.get();
                return ResponseEntity.ok(Map.of(
                    "authenticated", true,
                    "user", buildUserPayload(user)
                ));
            }
        }
        return ResponseEntity.ok(Map.of("authenticated", false));
    }

    private Map<String, Object> buildUserPayload(User user) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("id", user.getId());
        payload.put("userId", user.getId());
        payload.put("username", user.getUsername());
        payload.put("uid", user.getUid());
        payload.put("role", user.getRole() != null ? user.getRole().name() : Role.USER.name());
        payload.put("mustChangePassword", user.isMustChangePassword());
        return payload;
    }
    
    @PostMapping("/logout")
    public ResponseEntity<?> logout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            String userId = (String) session.getAttribute("USER_ID");
            if(userId != null) auditLogRepository.save(new AuditLog("LOGOUT", userId, userId, ""));
            session.invalidate();
        }
        return ResponseEntity.ok(Map.of("success", true));
    }

    private ResponseEntity<?> genericAuthError() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Invalid authentication credentials."));
    }
}