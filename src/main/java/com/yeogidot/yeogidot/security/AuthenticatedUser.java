package com.yeogidot.yeogidot.security;

import com.yeogidot.yeogidot.exception.UnauthenticatedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.security.Principal;

public record AuthenticatedUser(Long id, String email) implements Principal {
    @Override
    public String getName() {
        return email;
    }

    public static Long currentId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof AuthenticatedUser user)) {
            throw new UnauthenticatedException("인증이 필요합니다.");
        }
        return user.id();
    }
}
