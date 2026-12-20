package com.yeogidot.yeogidot.controller;

import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.support.TestImages;
import com.yeogidot.yeogidot.repository.UserRepository;
import com.yeogidot.yeogidot.security.JwtTokenProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestTemplate;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 Tomcat으로 요청당 사진 수 한도를 확인한다.
 * Tomcat 기본 파트 수 한도(50)에서는 사진 50장 요청이 HTTP 500으로 실패했다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.location=classpath:context-test.properties",
        "spring.datasource.url=jdbc:h2:mem:upload-file-count;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.servlet.multipart.max-file-size=10MB",
        "spring.servlet.multipart.max-request-size=50MB",
        "app.upload.max-photos-per-request=60"
})
class UploadFileCountLimitIntegrationTest {
    private static final int LIMIT = 60;

    @MockitoBean S3Client s3Client;
    @MockitoBean RestTemplate restTemplate;
    @MockitoBean StringRedisTemplate redisTemplate;

    @LocalServerPort int port;
    @Autowired UserRepository users;
    @Autowired JwtTokenProvider tokens;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void 사진_50장_이상도_설정한_한도까지는_한_번에_올린다() throws Exception {
        HttpResponse<String> response = upload(LIMIT);

        assertThat(response.statusCode()).isEqualTo(201);
    }

    @Test
    void 한도를_넘으면_500이_아니라_413과_최대_장수를_알려준다() throws Exception {
        HttpResponse<String> response = upload(LIMIT + 1);

        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.body())
                .contains("\"error\":\"TOO_MANY_FILES\"")
                .contains("\"maxFiles\":" + LIMIT);
    }

    private HttpResponse<String> upload(int photos) throws Exception {
        User saved = users.save(User.create(UUID.randomUUID() + "@example.invalid", "test-only"));
        String authorization = "Bearer " + tokens.createToken(users.findById(saved.getId()).orElseThrow());

        String boundary = "----limit" + UUID.randomUUID();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        StringBuilder metadata = new StringBuilder("[");
        byte[] photo = TestImages.webp(1024);
        for (int i = 0; i < photos; i++) {
            String name = "p" + i + ".webp";
            metadata.append(i == 0 ? "" : ",").append("{\"originalName\":\"").append(name)
                    .append("\",\"takenAt\":\"2026-04-01T10:00:00\"}");
            write(body, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"files\"; filename=\"" + name
                    + "\"\r\nContent-Type: image/webp\r\n\r\n");
            body.writeBytes(photo);
            write(body, "\r\n");
        }
        metadata.append("]");
        write(body, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"metadata\"\r\n\r\n" + metadata + "\r\n--" + boundary + "--\r\n");

        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/photos/upload"))
                .header("Authorization", authorization)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void write(ByteArrayOutputStream out, String text) {
        out.writeBytes(text.getBytes(StandardCharsets.UTF_8));
    }
}
