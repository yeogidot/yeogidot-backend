package com.yeogidot.yeogidot.service.photo.upload;

import org.springframework.transaction.support.TransactionOperations;

import com.yeogidot.yeogidot.service.GcsService;
import com.yeogidot.yeogidot.service.GeoCodingService;
import com.yeogidot.yeogidot.service.PhotoService;
import com.yeogidot.yeogidot.service.R2DeletionTaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeogidot.yeogidot.entity.Photo;
import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.repository.CommentRepository;
import com.yeogidot.yeogidot.repository.PhotoRepository;
import com.yeogidot.yeogidot.repository.TravelDayRepository;
import com.yeogidot.yeogidot.repository.UserRepository;
import com.yeogidot.yeogidot.security.OwnershipValidator;
import com.yeogidot.yeogidot.support.TestImages;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.CRC32;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PhotoUploadValidationTest {
    private final PhotoRepository photos = mock(PhotoRepository.class);
    private final GcsService storage = mock(GcsService.class);
    private final User owner = User.builder().id(1L).email("test@example.invalid").password("unused").build();
    private PhotoService service;

    @BeforeEach void setup() {
        service = new PhotoService(photos, mock(CommentRepository.class), storage, mock(GeoCodingService.class),
                new ObjectMapper(), mock(TravelDayRepository.class), new OwnershipValidator(), mock(R2DeletionTaskService.class), mock(UserRepository.class), TransactionOperations.withoutTransaction());
    }

    @Test void 허용하지_않은_확장자는_업로드하지_않는다() {
        assertThatThrownBy(() -> service.uploadPhotos(List.of(new MockMultipartFile("files", "a.exe", "image/jpeg", new byte[]{1})), "[]", owner))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("확장자");
        verifyNoInteractions(storage, photos);
    }

    @Test void 허용하지_않은_MIME은_업로드하지_않는다() {
        assertThatThrownBy(() -> service.uploadPhotos(List.of(new MockMultipartFile("files", "a.jpg", "text/plain", new byte[]{1})), "[]", owner))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("파일 형식");
        verifyNoInteractions(storage, photos);
    }

    @Test void 확장자와_MIME이_정상이어도_이미지_내용이_아니면_거절한다() {
        assertThatThrownBy(() -> service.uploadPhotos(List.of(new MockMultipartFile("files", "a.jpg", "image/jpeg", new byte[]{1, 2, 3})), "[]", owner))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("이미지");
        verifyNoInteractions(storage, photos);
    }

    @Test void 두번째_파일이_잘못되어도_첫번째_파일부터_전송하지_않는다() throws Exception {
        assertThatThrownBy(() -> service.uploadPhotos(List.of(png(), new MockMultipartFile("files", "bad.jpg", "image/jpeg", new byte[]{1})), "[]", owner))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(storage, photos);
    }

    @Test void 검증_읽기실패_후에도_다음_사진을_처리한다() throws Exception {
        var broken = new MockMultipartFile("files", "broken.png", "image/png", new byte[]{1}) {
            @Override public InputStream getInputStream() throws IOException { throw new IOException("test-read-failure"); }
        };
        assertThatThrownBy(() -> service.uploadPhotos(List.of(broken), "[]", owner))
                .isInstanceOf(IllegalArgumentException.class).hasRootCauseMessage("test-read-failure");
        var good = png();
        when(storage.uploadFile(good)).thenReturn("https://storage.example.invalid/good.png");
        when(photos.save(any(Photo.class))).thenAnswer(invocation -> invocation.getArgument(0));
        service.uploadPhotos(List.of(good), "[{\"originalName\":\"good.png\",\"takenAt\":\"2026-10-17T10:00:00\"}]", owner);
        verify(storage).uploadFile(good);
    }

    @Test void 잘못된_메타데이터에는_사진을_전송하지_않는다() throws Exception {
        var good = png();
        assertThatThrownBy(() -> service.uploadPhotos(List.of(good), "not-json", owner))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("메타데이터");
        verifyNoInteractions(storage, photos);
    }

    @Test void 검증_대기가_인터럽트되면_플래그를_유지하고_업로드하지_않는다() throws Exception {
        var good = png();
        try {
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> service.uploadPhotos(List.of(good), "[]", owner))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("인터럽트");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verifyNoInteractions(storage, photos);
        } finally { Thread.interrupted(); }
    }

    @Test void 형식_표시가_없는_webp_파일은_거절한다() {
        var fake = new MockMultipartFile("files", "a.webp", "image/webp", "not-an-image-file".getBytes(StandardCharsets.US_ASCII));
        assertThatThrownBy(() -> service.uploadPhotos(List.of(fake), "[]", owner))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("이미지");
        verifyNoInteractions(storage, photos);
    }

    @Test void 형식_표시가_맞는_WebP는_풀지_않고_전송한다() throws Exception {
        var webp = new MockMultipartFile("files", "a.webp", "image/webp", TestImages.webp(64));
        when(storage.uploadFile(webp)).thenReturn("https://storage.example.invalid/a.webp");
        when(photos.save(any(Photo.class))).thenAnswer(invocation -> invocation.getArgument(0));
        service.uploadPhotos(List.of(webp), "[{\"originalName\":\"a.webp\",\"takenAt\":\"2026-10-17T10:00:00\"}]", owner);
        verify(storage).uploadFile(webp);
    }

    @Test void 정상_JPEG는_통과한다() throws Exception {
        BufferedImage image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        var out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        var jpeg = new MockMultipartFile("files", "a.jpeg", "image/jpeg", out.toByteArray());
        when(storage.uploadFile(jpeg)).thenReturn("https://storage.example.invalid/a.jpeg");
        when(photos.save(any(Photo.class))).thenAnswer(invocation -> invocation.getArgument(0));
        service.uploadPhotos(List.of(jpeg), "[{\"originalName\":\"a.jpeg\",\"takenAt\":\"2026-10-17T10:00:00\"}]", owner);
        verify(storage).uploadFile(jpeg);
    }

    @Test void 확장자나_MIME이_실제_형식과_다르면_거절한다() throws Exception {
        byte[] png = png().getBytes();
        // 이름만 .webp로 바꿔 내용 검사를 건너뛰고, MIME으로 서버 압축(원본 크기로 풀기)을 받던 경로
        rejects(new MockMultipartFile("files", "a.webp", "image/jpeg", png), "형식 정보가 서로 다릅니다");
        rejects(new MockMultipartFile("files", "a.png", "image/webp", png), "형식 정보가 서로 다릅니다");
        rejects(new MockMultipartFile("files", "a.webp", "image/webp", png), "실제 이미지 형식이 다릅니다");
        rejects(new MockMultipartFile("files", "a.jpg", "image/jpeg", png), "실제 이미지 형식이 다릅니다");
        rejects(new MockMultipartFile("files", "a.png", "application/octet-stream", TestImages.webp(64)), "실제 이미지 형식이 다릅니다");
        verifyNoInteractions(storage, photos);
    }

    private void rejects(MockMultipartFile file, String message) {
        assertThatThrownBy(() -> service.uploadPhotos(List.of(file), "[]", owner))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
    }

    @Test void 해상도가_한도를_넘는_PNG는_풀기_전에_거절한다() {
        // 머리 부분만 10000×10000(1억 화소)이고 본문은 거의 없는 PNG. 풀려고 했다면 해상도가 아니라 읽기 오류가 난다.
        var huge = new MockMultipartFile("files", "huge.png", "image/png", pngHeaderOnly(10_000, 10_000, 8, 2));
        assertThatThrownBy(() -> service.uploadPhotos(List.of(huge), "[]", owner))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("해상도");
        verifyNoInteractions(storage, photos);
    }

    @Test void 화소_수가_한도_안이어도_16비트_PNG는_풀었을_때_크기로_거절한다() {
        // 6000×5000은 3,000만 화소지만 16비트 RGBA는 화소당 8바이트라 풀면 240MB다.
        var deep = new MockMultipartFile("files", "deep.png", "image/png", pngHeaderOnly(6_000, 5_000, 16, 6));
        assertThatThrownBy(() -> service.uploadPhotos(List.of(deep), "[]", owner))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("해상도");
        verifyNoInteractions(storage, photos);
    }

    @Test void 화소_수가_한도_안의_8비트_PNG는_해상도로_거절하지_않는다() {
        // 6000×5000 8비트 RGB는 한도 안이므로 해상도 검사를 지나 실제로 풀다가, 본문이 없어 읽기 오류로 거절된다.
        var normal = new MockMultipartFile("files", "normal.png", "image/png", pngHeaderOnly(6_000, 5_000, 8, 2));
        assertThatThrownBy(() -> service.uploadPhotos(List.of(normal), "[]", owner))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("읽는 중 오류");
        verifyNoInteractions(storage, photos);
    }

    /** IHDR(가로, 세로, 비트 깊이, 색 형식)만 실제 값이고 이미지 데이터는 비어 있는 PNG */
    private static byte[] pngHeaderOnly(int width, int height, int bitDepth, int colorType) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        chunk(out, "IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height)
                .put((byte) bitDepth).put((byte) colorType).put((byte) 0).put((byte) 0).put((byte) 0).array());
        chunk(out, "IDAT", new byte[]{0x78, (byte) 0x9C, 0x03, 0x00, 0x00, 0x00, 0x00, 0x01});
        chunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void chunk(ByteArrayOutputStream out, String type, byte[] data) {
        byte[] name = type.getBytes(StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(name);
        crc.update(data);
        out.writeBytes(ByteBuffer.allocate(4).putInt(data.length).array());
        out.writeBytes(name);
        out.writeBytes(data);
        out.writeBytes(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }

    private MockMultipartFile png() throws IOException {
        BufferedImage image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        try (var out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", out);
            return new MockMultipartFile("files", "good.png", "image/png", out.toByteArray());
        } finally { image.flush(); }
    }
}
