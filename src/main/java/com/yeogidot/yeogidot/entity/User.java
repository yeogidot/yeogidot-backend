package com.yeogidot.yeogidot.entity;

import jakarta.persistence.*;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.*;
import java.time.Instant;

// 유저 엔티티

@Entity
@Getter
@Builder
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "users", uniqueConstraints =
        @UniqueConstraint(name = "uk_users_nickname_key", columnNames = "nickname_key"))
public class User extends BaseTimeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "user_id")
    private Long id;

    @Column(nullable = false, unique = true)
    private String email;

    // 닉네임 없이 가입한 기존 회원의 데이터는 null일 수 있다.
    @Column(length = 20)
    private String nickname;

    @JsonIgnore
    @Column(name = "nickname_key", length = 20)
    private String nicknameKey;

    public void changeNickname(String value) {
        Nickname normalized = Nickname.of(value);
        this.nickname = normalized.display();
        this.nicknameKey = normalized.key();
    }

    @PrePersist
    @PreUpdate
    private void normalizeNickname() {
        // Builder 등 다른 저장 경로에서도 표시 이름과 중복 키가 어긋나지 않게 한다.
        if (nickname == null) {
            nicknameKey = null;
        } else {
            changeNickname(nickname);
        }
    }

    @Column(nullable = false)
    private String password;

    // 기존 JWT의 발급 시각 검증과 이전 버전 앱으로 롤백했을 때의 비밀번호 변경 감지에 사용한다.
    @Builder.Default
    @Column(name = "password_changed_at", nullable = false)
    private Instant passwordChangedAt = Instant.now();

    @JsonIgnore
    @Column(name = "auth_version", nullable = false)
    private long authVersion;

    public static User create(String email, String password) {
        User user = new User();
        user.email = email;
        user.password = password;
        return user;
    }

    // 서비스에서 사용자 행을 잠근 뒤 비밀번호와 이전 토큰의 무효화 기준을 함께 변경한다.
    public void updatePassword(String encodedPassword) {
        this.password = encodedPassword;
        this.passwordChangedAt = Instant.now();
        this.authVersion = Math.incrementExact(authVersion);
    }
}
