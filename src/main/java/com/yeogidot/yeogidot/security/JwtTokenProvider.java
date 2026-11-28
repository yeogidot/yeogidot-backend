package com.yeogidot.yeogidot.security;

import com.yeogidot.yeogidot.entity.User;
import io.jsonwebtoken.*;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.Key;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;

@Component
public class JwtTokenProvider {

    static final String USER_ID_CLAIM = "userId";
    static final String CREDENTIAL_VERSION_CLAIM = "credentialVersion";

    @Value("${jwt.secret}")
    private String secretKey;

    @Value("${jwt.expiration}")
    private long validityInMilliseconds;

    private Key key;
    private JwtParser jwtParser;

    @PostConstruct
    protected void init() {
        byte[] keyBytes = Base64.getDecoder().decode(secretKey);
        this.key = Keys.hmacShaKeyFor(keyBytes);
        this.jwtParser = Jwts.parserBuilder().setSigningKey(key).build();
    }

    // 토큰 생성
    public String createToken(User user) {
        Claims claims = Jwts.claims().setSubject(user.getEmail());
        claims.put(USER_ID_CLAIM, user.getId());
        claims.put(CREDENTIAL_VERSION_CLAIM, credentialVersion(user.getAuthVersion(), user.getPasswordChangedAt()));

        Date now = new Date();
        Date validity = new Date(now.getTime() + validityInMilliseconds);

        return Jwts.builder()
                .setClaims(claims)
                .setIssuedAt(now)
                .setExpiration(validity)
                .signWith(key, SignatureAlgorithm.HS256)
                .compact();
    }

    static String credentialVersion(long authVersion, Instant passwordChangedAt) {
        // 이전 버전 앱에서 바꾼 비밀번호도 확인할 수 있도록 DB의 변경 시각을 함께 넣는다.
        return authVersion + ":" + passwordChangedAt;
    }

    Claims parseClaims(String token) {
        return jwtParser.parseClaimsJws(token).getBody();
    }

    // 토큰 남은 만료 시간 반환 (ms)
    public long getExpiration(String token) {
        Date expiration = parseClaims(token).getExpiration();
        return expiration.getTime() - System.currentTimeMillis();
    }
}
