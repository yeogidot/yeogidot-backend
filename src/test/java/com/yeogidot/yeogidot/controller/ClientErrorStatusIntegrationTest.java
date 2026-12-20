package com.yeogidot.yeogidot.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.exception.GlobalExceptionHandler;
import com.yeogidot.yeogidot.repository.UserRepository;
import com.yeogidot.yeogidot.security.JwtTokenProvider;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestTemplate;
import software.amazon.awssdk.services.s3.S3Client;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 클라이언트가 잘못 보낸 요청이 500이 아니라 4xx로 응답되는지 확인한다.
 */
@SpringBootTest(properties = "spring.config.location=classpath:context-test.properties")
@AutoConfigureMockMvc
class ClientErrorStatusIntegrationTest {
    @MockitoBean S3Client s3Client;
    @MockitoBean RestTemplate restTemplate;
    @MockitoBean StringRedisTemplate redisTemplate;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired JwtTokenProvider tokens;
    @Value("${jwt.secret}") String jwtSecret;
    private String authorization;

    @BeforeEach
    void createUser() {
        User saved = users.save(User.create(UUID.randomUUID() + "@example.invalid", "test-only"));
        authorization = "Bearer " + tokens.createToken(users.findById(saved.getId()).orElseThrow());
    }

    @Test
    void 지원하지_않는_메서드는_405() throws Exception {
        mvc.perform(get("/api/auth/login"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", containsString("POST")))
                .andExpect(jsonPath("$.status").value(405));
    }

    @Test
    void 없는_주소는_404() throws Exception {
        mvc.perform(get("/api/no-such-path").header("Authorization", authorization))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));
    }

    @Test
    void 지원하지_않는_요청_형식은_415() throws Exception {
        mvc.perform(post("/api/auth/login").contentType("text/plain").content("x"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.status").value(415));
    }

    @Test
    void 만료되거나_형식이_틀린_토큰으로_로그아웃해도_성공한다() throws Exception {
        String expired = Jwts.builder()
                .setSubject("expired@example.invalid")
                .setExpiration(new Date(System.currentTimeMillis() - 60_000))
                .signWith(Keys.hmacShaKeyFor(Base64.getDecoder().decode(jwtSecret)), SignatureAlgorithm.HS256)
                .compact();
        mvc.perform(post("/api/auth/logout").header("Authorization", "Bearer " + expired))
                .andExpect(status().isOk());
        mvc.perform(post("/api/auth/logout").header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isOk());
    }

    @Test
    void 여행_제목이_없거나_255자를_넘으면_400() throws Exception {
        long photoId = upload("[{\"originalName\":\"a.png\",\"takenAt\":\"2026-04-03T10:00:00\"}]").get(0).get("id").asLong();

        mvc.perform(post("/api/travels").header("Authorization", authorization).contentType("application/json")
                        .content(json.writeValueAsString(Map.of("photoIds", List.of(photoId), "representativePhotoId", photoId))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/travels").header("Authorization", authorization).contentType("application/json")
                        .content(json.writeValueAsString(Map.of("title", "a".repeat(256),
                                "photoIds", List.of(photoId), "representativePhotoId", photoId))))
                .andExpect(status().isBadRequest());

        long travelId = createTravel(photoId);
        mvc.perform(patch("/api/travels/{id}", travelId).header("Authorization", authorization).contentType("application/json")
                        .content(json.writeValueAsString(Map.of("title", "a".repeat(256)))))
                .andExpect(status().isBadRequest());
        mvc.perform(patch("/api/travels/{id}", travelId).header("Authorization", authorization).contentType("application/json")
                        .content("{\"title\":\" \"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 일기_내용이_없으면_400() throws Exception {
        long photoId = upload("[{\"originalName\":\"a.png\",\"takenAt\":\"2026-04-03T10:00:00\"}]").get(0).get("id").asLong();
        long travelId = createTravel(photoId);
        long dayId = firstDay(travelId).get("dayId").asLong();

        mvc.perform(post("/api/travels/days/{dayId}/logs", dayId).header("Authorization", authorization)
                        .contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/travels/days/{dayId}/logs", dayId).header("Authorization", authorization)
                        .contentType("application/json").content("{\"content\":\"일기\"}"))
                .andExpect(status().isCreated());
        long logId = firstDay(travelId).at("/diary/logId").asLong();
        mvc.perform(put("/api/travels/logs/{logId}", logId).header("Authorization", authorization)
                        .contentType("application/json").content("{\"content\":null}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 일차를_추가할_때_날짜가_없으면_400() throws Exception {
        long photoId = upload("[{\"originalName\":\"a.png\",\"takenAt\":\"2026-04-03T10:00:00\"}]").get(0).get("id").asLong();
        long travelId = createTravel(photoId);

        mvc.perform(post("/api/travels/{travelId}/days", travelId).header("Authorization", authorization)
                        .contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 촬영시각_형식이_틀리거나_없으면_400() throws Exception {
        long photoId = upload("[{\"originalName\":\"a.png\",\"takenAt\":\"2026-04-03T10:00:00\"}]").get(0).get("id").asLong();

        mvc.perform(put("/api/photos/{id}/taken-at", photoId).header("Authorization", authorization)
                        .contentType("application/json").content("{\"takenAt\":\"2025/01/15 14:30\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/photos/{id}/taken-at", photoId).header("Authorization", authorization)
                        .contentType("application/json").content("{\"content\":\"2025-01-15T14:30:00\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 사진_수정의_위도_경도가_범위를_벗어나면_400() throws Exception {
        long photoId = upload("[{\"originalName\":\"a.png\",\"takenAt\":\"2026-04-03T10:00:00\"}]").get(0).get("id").asLong();

        mvc.perform(patch("/api/photos/{id}", photoId).header("Authorization", authorization)
                        .contentType("application/json").content("{\"latitude\":200,\"longitude\":10}"))
                .andExpect(status().isBadRequest());
        mvc.perform(patch("/api/photos/{id}", photoId).header("Authorization", authorization)
                        .contentType("application/json").content("{\"latitude\":10,\"longitude\":-181}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 업로드_위치가_범위를_벗어나면_위치_없이_저장한다() throws Exception {
        // 위도 95는 DB 컬럼에는 들어가지만 잘못된 값이고, 200은 DB 저장에 실패하던 값이다.
        for (String latitude : List.of("95", "200")) {
            long photoId = upload("[{\"originalName\":\"a.png\",\"latitude\":" + latitude + ",\"longitude\":10}]")
                    .get(0).get("id").asLong();

            mvc.perform(get("/api/photos/{id}", photoId).header("Authorization", authorization))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.latitude").value(org.hamcrest.Matchers.nullValue()))
                    .andExpect(jsonPath("$.longitude").value(org.hamcrest.Matchers.nullValue()));
        }
    }

    @Test
    void 없는_공유_링크는_404() throws Exception {
        mvc.perform(get("/api/travels/share/{token}", "no-such-token"))
                .andExpect(status().isNotFound());
    }

    @Test
    void 서버_내부_상태_오류는_404가_아니라_500이고_메시지를_숨긴다() {
        var response = new GlobalExceptionHandler()
                .handleIllegalStateException(new IllegalStateException("지역 정보 조회 대기 시간 초과"));

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).doesNotContainValue("지역 정보 조회 대기 시간 초과");
    }

    private JsonNode upload(String metadata) throws Exception {
        var response = mvc.perform(uploadRequest(metadata, "a.png"))
                .andExpect(status().isCreated())
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).get("uploadedPhotos");
    }

    private org.springframework.test.web.servlet.RequestBuilder uploadRequest(String metadata, String filename) throws Exception {
        var request = multipart("/api/photos/upload");
        try (var out = new ByteArrayOutputStream()) {
            ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", out);
            request.file(new MockMultipartFile("files", filename, "image/png", out.toByteArray()));
        }
        return request.param("metadata", metadata).header("Authorization", authorization);
    }

    private long createTravel(long photoId) throws Exception {
        var response = mvc.perform(post("/api/travels").header("Authorization", authorization).contentType("application/json")
                        .content(json.writeValueAsString(Map.of(
                                "title", "오류 응답 테스트",
                                "photoIds", List.of(photoId),
                                "representativePhotoId", photoId))))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        return Long.parseLong(response.getContentAsString());
    }

    private JsonNode firstDay(long travelId) throws Exception {
        var detail = mvc.perform(get("/api/travels/{id}", travelId).header("Authorization", authorization))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(detail.getContentAsByteArray()).at("/days/0");
    }
}
