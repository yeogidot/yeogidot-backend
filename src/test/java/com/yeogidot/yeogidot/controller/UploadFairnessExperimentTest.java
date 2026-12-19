package com.yeogidot.yeogidot.controller;

import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.support.TestImages;
import com.yeogidot.yeogidot.repository.UserRepository;
import com.yeogidot.yeogidot.security.JwtTokenProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestTemplate;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 업로드 공정성 실험: 다른 사용자가 사진을 많이 올리는 동안, 사진 1장을 올리는 사용자가 얼마나 기다리는지 측정한다.
 *
 * - 실제 Tomcat·Spring·H2, 모의 R2(PutObject 마다 고정 지연). 운영 수치가 아니다.
 * - 앱이 보내는 WebP 경로(서버 디코딩·압축 없음)를 사용한다.
 * - 실행: RUN_UPLOAD_EXPERIMENT=true ./gradlew test --tests "*UploadFairnessExperimentTest"
 *   선택: UPLOAD_EXPERIMENT_R2_DELAY_MS(기본 1500), UPLOAD_EXPERIMENT_REPEAT(기본 3),
 *         UPLOAD_EXPERIMENT_LARGE_SIZES(큰 업로드 1건의 사진 수, 기본 20,49. 50장부터는 Tomcat 파트 수 한도로 거부된다)
 *         UPLOAD_EXPERIMENT_LARGE_COUNTS(동시에 올리는 20장 업로드 건수, 기본 3)
 * 결과: build/reports/upload-experiment/fairness.md
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.location=classpath:context-test.properties",
        "spring.datasource.url=jdbc:h2:mem:upload-fairness;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.servlet.multipart.max-file-size=10MB",
        "spring.servlet.multipart.max-request-size=200MB"
})
@EnabledIfEnvironmentVariable(named = "RUN_UPLOAD_EXPERIMENT", matches = "(?i)true")
class UploadFairnessExperimentTest {
    private static final int PHOTO_BYTES = 200 * 1024;
    private static final long SMALL_UPLOAD_START_DELAY_MS = 300;

    @MockitoBean S3Client s3Client;
    @MockitoBean RestTemplate restTemplate;
    @MockitoBean StringRedisTemplate redisTemplate;

    @LocalServerPort int port;
    @Autowired UserRepository users;
    @Autowired JwtTokenProvider tokens;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private long r2DelayMs;

    @BeforeEach
    void slowR2() {
        r2DelayMs = Long.parseLong(System.getenv().getOrDefault("UPLOAD_EXPERIMENT_R2_DELAY_MS", "1500"));
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(invocation -> {
            Thread.sleep(r2DelayMs);
            return PutObjectResponse.builder().build();
        });
    }

    private record Scenario(String name, int largeUploads, int largePhotos) {}

    private record Run(long smallMillis, int smallStatus, List<Long> largeMillis, List<Integer> largeStatus) {
        boolean largeOk() { return largeStatus.stream().allMatch(status -> status == 201); }
    }

    @Test
    void measureSmallUploadWaitDuringLargeUploads() throws Exception {
        int repeat = Integer.parseInt(System.getenv().getOrDefault("UPLOAD_EXPERIMENT_REPEAT", "3"));
        List<Scenario> scenarios = new ArrayList<>();
        scenarios.add(new Scenario("1장 단독", 0, 0));
        for (String size : System.getenv().getOrDefault("UPLOAD_EXPERIMENT_LARGE_SIZES", "20,49").split(",")) {
            int photos = Integer.parseInt(size.trim());
            scenarios.add(new Scenario(photos + "장 업로드 1건 진행 중", 1, photos));
        }
        for (String count : System.getenv().getOrDefault("UPLOAD_EXPERIMENT_LARGE_COUNTS", "3").split(",")) {
            int uploads = Integer.parseInt(count.trim());
            scenarios.add(new Scenario("20장 업로드 " + uploads + "건 진행 중", uploads, 20));
        }

        upload(token(), 1); // 워밍업

        StringBuilder text = new StringBuilder()
                .append("# 큰 업로드 중 작은 업로드의 대기 (로컬, 모의 R2)\n\n")
                .append(String.format("- 조건: WebP 각 %dKB, 모의 R2 PutObject 지연 %dms, 작은 업로드 1장은 큰 업로드 시작 %dms 뒤 요청%n",
                        PHOTO_BYTES / 1024, r2DelayMs, SMALL_UPLOAD_START_DELAY_MS))
                .append(String.format("- 실행 환경: CPU %d개, 공용 스레드 풀 병렬도 %d%n",
                        Runtime.getRuntime().availableProcessors(), ForkJoinPool.getCommonPoolParallelism()))
                .append("- H2 메모리 DB와 모의 R2를 사용한 로컬 실험이며 운영 수치가 아니다.\n\n")
                .append("| 상황 | 회차 | 1장 업로드 완료 (ms) | 큰 업로드 완료 (ms) | 실패 (HTTP 상태) |\n| --- | ---: | ---: | --- | --- |\n");

        List<Run> all = new ArrayList<>();
        for (Scenario scenario : scenarios) {
            for (int i = 1; i <= repeat; i++) {
                Run run = run(scenario.largeUploads(), scenario.largePhotos());
                all.add(run);
                text.append(String.format("| %s | %d | %d | %s | %s |%n", scenario.name(), i, run.smallMillis(),
                        run.largeMillis().isEmpty() ? "-" : run.largeMillis().toString(),
                        run.smallStatus() == 201 && run.largeOk() ? "" : "1장 " + run.smallStatus() + ", 큰 업로드 " + run.largeStatus()));
            }
        }

        String report = text.toString();
        System.out.println(report);
        Path out = Path.of("build", "reports", "upload-experiment", "fairness.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, report, StandardCharsets.UTF_8);
        assertThat(all).hasSize(scenarios.size() * repeat);
    }

    private Run run(int largeUploads, int largePhotos) throws Exception {
        String small = token();
        List<String> large = new ArrayList<>();
        for (int i = 0; i < largeUploads; i++) large.add(token());

        ExecutorService executor = Executors.newFixedThreadPool(largeUploads + 1);
        try {
            List<Future<long[]>> largeFutures = new ArrayList<>();
            for (String authorization : large) {
                largeFutures.add(executor.submit(() -> upload(authorization, largePhotos)));
            }
            if (largeUploads > 0) Thread.sleep(SMALL_UPLOAD_START_DELAY_MS);
            long[] smallResult = executor.submit(() -> upload(small, 1)).get();

            List<Long> largeMillis = new ArrayList<>();
            List<Integer> largeStatus = new ArrayList<>();
            for (Future<long[]> future : largeFutures) {
                long[] result = future.get();
                largeMillis.add(result[0]);
                largeStatus.add((int) result[1]);
            }
            return new Run(smallResult[0], (int) smallResult[1], largeMillis, largeStatus);
        } finally {
            executor.shutdownNow();
        }
    }

    private String token() {
        User saved = users.save(User.create(UUID.randomUUID() + "@example.invalid", "test-only"));
        return "Bearer " + tokens.createToken(users.findById(saved.getId()).orElseThrow());
    }

    /** @return {걸린 시간 ms, HTTP 상태} */
    private long[] upload(String authorization, int photos) {
        String boundary = "----experiment" + UUID.randomUUID();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        StringBuilder metadata = new StringBuilder("[");
        byte[] photo = TestImages.webp(PHOTO_BYTES);
        new Random(42).nextBytes(photo);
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
                .timeout(Duration.ofSeconds(300))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
        long begin = System.nanoTime();
        int status;
        try {
            status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (Exception exception) {
            status = -1;
        }
        return new long[]{(System.nanoTime() - begin) / 1_000_000, status};
    }

    private static void write(ByteArrayOutputStream out, String text) {
        out.writeBytes(text.getBytes(StandardCharsets.UTF_8));
    }
}
