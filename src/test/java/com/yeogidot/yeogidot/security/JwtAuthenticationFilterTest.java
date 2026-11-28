package com.yeogidot.yeogidot.security;

import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.repository.UserRepository;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.projection.SpelAwareProxyProjectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.SecretKey;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JwtAuthenticationFilterTest {
    private static final String EMAIL = "traveler@example.invalid";
    private final SecretKey key = Keys.secretKeyFor(SignatureAlgorithm.HS256);
    private final JwtTokenProvider provider = spy(new JwtTokenProvider());
    private final UserRepository repository = mock(UserRepository.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final JwtAuthenticationFilter filter = new JwtAuthenticationFilter(provider, redis, repository);
    private final Instant issuedAt = Instant.now().minusSeconds(2).truncatedTo(ChronoUnit.SECONDS);

    @BeforeEach
    void initializeProvider() {
        ReflectionTestUtils.setField(provider, "secretKey", Base64.getEncoder().encodeToString(key.getEncoded()));
        ReflectionTestUtils.setField(provider, "validityInMilliseconds", 60_000L);
        provider.init();
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void authenticatedRequestParsesTokenOnlyOnce() throws Exception {
        User user = account(1L, 0, Instant.EPOCH);
        String token = provider.createToken(user);

        assertThat(status(token, user)).isEqualTo(200);
        verify(provider).parseClaims(token);
        assertThat(SecurityContextHolder.getContext().getAuthentication().getPrincipal())
                .isEqualTo(new AuthenticatedUser(user.getId(), EMAIL));
    }

    @Test
    void newTokenWorksWhenIssuedAtIsEarlierInTheSameSecondAsSignup() throws Exception {
        User user = account(1L, 0, issuedAt.plusMillis(500));
        String token = sign(versionedJwt(user));

        assertThat(status(token, user)).isEqualTo(200);
    }

    @Test
    void newPasswordRejectsOlderTokenIssuedInSameSecond() throws Exception {
        User previous = account(1L, 0, issuedAt.minusSeconds(60));
        User current = account(1L, 1, issuedAt.plusMillis(750));

        assertThat(status(sign(versionedJwt(previous)), current)).isEqualTo(401);
        assertThat(status(sign(versionedJwt(current)), current)).isEqualTo(200);
    }

    @Test
    void legacyTokenRemainsUsableUntilCredentialsChange() throws Exception {
        String legacy = sign(jwt(1L));
        User unchanged = account(1L, 0, issuedAt.minusSeconds(60));
        assertThat(status(legacy, unchanged)).isEqualTo(200);
        User changed = account(1L, 1, issuedAt.minusSeconds(60));
        assertThat(status(legacy, changed)).isEqualTo(401);
    }

    @Test
    void legacyTokenIssuedBeforePasswordChangeStaysRejected() throws Exception {
        User unchangedVersion = account(1L, 0, issuedAt.plusMillis(500));

        assertThat(status(sign(jwt(1L)), unchangedVersion)).isEqualTo(401);
    }

    @Test
    void replacedAccountRejectsBothVersionedAndLegacyTokens() throws Exception {
        User removed = account(1L, 0, issuedAt.minusSeconds(60));
        User replacement = account(2L, 0, removed.getPasswordChangedAt());

        assertThat(status(sign(versionedJwt(removed)), replacement)).isEqualTo(401);
        assertThat(status(sign(jwt(removed.getId())), replacement)).isEqualTo(401);
    }

    @Test
    void passwordChangeByPreviousAppVersionStillInvalidatesNewTokens() throws Exception {
        User previous = account(1L, 0, issuedAt.minusSeconds(60));
        User changed = account(1L, 0, issuedAt.plusMillis(500));

        assertThat(status(sign(versionedJwt(previous)), changed)).isEqualTo(401);
    }

    @Test
    void malformedVersionDoesNotFallBackToLegacyValidation() throws Exception {
        User user = account(1L, 0, issuedAt.minusSeconds(60));
        String token = sign(jwt(user.getId()).claim(JwtTokenProvider.CREDENTIAL_VERSION_CLAIM, 0));

        assertThat(status(token, user)).isEqualTo(401);
    }

    private User account(Long id, long version, Instant passwordChangedAt) {
        return User.builder().id(id).email(EMAIL).authVersion(version).passwordChangedAt(passwordChangedAt).build();
    }

    private JwtBuilder jwt(Long userId) {
        return Jwts.builder().setSubject(EMAIL).claim(JwtTokenProvider.USER_ID_CLAIM, userId)
                .setIssuedAt(Date.from(issuedAt)).setExpiration(Date.from(Instant.now().plusSeconds(60)));
    }

    private JwtBuilder versionedJwt(User user) {
        return jwt(user.getId()).claim(JwtTokenProvider.CREDENTIAL_VERSION_CLAIM,
                JwtTokenProvider.credentialVersion(user.getAuthVersion(), user.getPasswordChangedAt()));
    }

    private String sign(JwtBuilder builder) {
        return builder.signWith(key, SignatureAlgorithm.HS256).compact();
    }

    private int status(String token, User user) throws Exception {
        SecurityContextHolder.clearContext();
        var state = new SpelAwareProxyProjectionFactory()
                .createProjection(UserRepository.AuthenticationState.class, user);
        when(repository.findAuthenticationStateByEmail(EMAIL)).thenReturn(Optional.of(state));
        var request = new MockHttpServletRequest("GET", "/api/travels");
        request.addHeader("Authorization", "Bearer " + token);
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        if (response.getStatus() == 200) {
            assertThat(chain.getRequest()).isSameAs(request);
        }
        return response.getStatus();
    }
}
