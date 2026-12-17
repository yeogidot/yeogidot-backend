package com.yeogidot.yeogidot.service;

import com.yeogidot.yeogidot.entity.Photo;
import com.yeogidot.yeogidot.observability.UploadTiming;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.coobird.thumbnailator.Thumbnails;
import net.coobird.thumbnailator.builders.ThumbnailParameterBuilder;
import net.coobird.thumbnailator.tasks.io.InputStreamImageSource;
import net.coobird.thumbnailator.util.exif.ExifFilterUtils;
import net.coobird.thumbnailator.util.exif.ExifUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;

/**
 * Cloudflare R2 Storage 파일 업로드 서비스 (S3 호환 API)
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GcsService {

    @Value("${r2.bucket}")
    private String bucketName;

    @Value("${r2.public-url}")
    private String publicUrl;

    private static final int MAP_THUMBNAIL_SIZE = 192;
    private static final long MAX_WEBP_THUMBNAIL_PIXELS = 64_000_000;

    private final S3Client s3Client;

    /**
     * R2에 파일 업로드 후 퍼블릭 URL 반환
     */
    public String uploadFile(MultipartFile file) throws IOException {
        String uuid = UUID.randomUUID().toString();
        String originalFilename = file.getOriginalFilename();
        String extension = "";

        if (originalFilename != null && originalFilename.contains(".")) {
            extension = originalFilename.substring(originalFilename.lastIndexOf("."));
        }

        String fileName = uuid + extension;

        log.info("📤 R2 업로드 시작: {} → {}", originalFilename, fileName);

        byte[] uploadBytes;
        try (var timing = UploadTiming.start("file_prepare")) {
            uploadBytes = compressIfImage(file);
            timing.success();
        }
        log.info("📦 파일 크기: {}KB → {}KB", file.getSize() / 1024, uploadBytes.length / 1024);

        PutObjectRequest putRequest;
        RequestBody requestBody;
        try (var timing = UploadTiming.start("r2_request_prepare")) {
            putRequest = PutObjectRequest.builder()
                .bucket(bucketName)
                .key(fileName)
                .contentType(file.getContentType())
                .build();
            requestBody = RequestBody.fromBytes(uploadBytes);
            timing.success();
        }

        try (var timing = UploadTiming.start("r2_put_object")) {
            s3Client.putObject(putRequest, requestBody);
            timing.success();
        }

        String fileUrl = publicUrl + "/" + fileName;
        log.info("✅ R2 업로드 완료: {}", fileUrl);

        return fileUrl;
    }

    public byte[] createMapThumbnail(String fileUrl) throws IOException {
        GetObjectRequest request = GetObjectRequest.builder().bucket(bucketName)
                .key(requireR2Key(fileUrl))
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(30))
                        .apiCallAttemptTimeout(Duration.ofSeconds(20)))
                .build();
        try (var input = s3Client.getObject(request);
             var imageInput = ImageIO.createImageInputStream(input)) {
            if (imageInput == null) throw new IOException("썸네일 입력 스트림을 만들 수 없습니다.");
            var readers = ImageIO.getImageReaders(imageInput);
            if (!readers.hasNext()) throw new IOException("지원하지 않는 썸네일 원본 형식입니다.");
            var reader = readers.next();
            try {
                reader.setInput(imageInput);
                String format = reader.getFormatName();
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                // WebP 디코더는 투명 채널 처리 중 원본 크기의 버퍼를 할당할 수 있다.
                if ("webp".equalsIgnoreCase(format) && (long) width * height > MAX_WEBP_THUMBNAIL_PIXELS) {
                    throw new IOException("WebP 썸네일 처리 가능 해상도를 초과했습니다.");
                }
                int sampling = Math.max(1, Math.max(width, height) / (MAP_THUMBNAIL_SIZE * 2));
                var params = reader.getDefaultReadParam();
                params.setSourceSubsampling(sampling, sampling, 0, 0);
                var orientation = "jpeg".equalsIgnoreCase(format)
                        ? ExifUtils.getExifOrientation(reader, 0)
                        : null;
                BufferedImage decoded = reader.read(0, params);
                BufferedImage oriented = decoded;
                try {
                    if (orientation != null) {
                        oriented = ExifFilterUtils.getFilterForOrientation(orientation).apply(decoded);
                    }
                    double scale = Math.min(1.0, (double) MAP_THUMBNAIL_SIZE
                            / Math.max(oriented.getWidth(), oriented.getHeight()));
                    int targetWidth = Math.max(1, (int) Math.round(oriented.getWidth() * scale));
                    int targetHeight = Math.max(1, (int) Math.round(oriented.getHeight() * scale));
                    var output = new ByteArrayOutputStream();
                    Thumbnails.of(oriented)
                            .forceSize(targetWidth, targetHeight)
                            .imageType(BufferedImage.TYPE_INT_RGB)
                            .outputFormat("jpeg")
                            .outputQuality(0.8)
                            .toOutputStream(output);
                    return output.toByteArray();
                } finally {
                    if (oriented != decoded) oriented.flush();
                    decoded.flush();
                }
            } finally {
                reader.dispose();
            }
        }
    }

    public void uploadMapThumbnail(String thumbnailUrl, byte[] content) {
        PutObjectRequest request = PutObjectRequest.builder().bucket(bucketName)
                .key(requireR2Key(thumbnailUrl)).contentType("image/jpeg")
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(5))
                        .apiCallAttemptTimeout(Duration.ofSeconds(3)))
                .build();
        s3Client.putObject(request, RequestBody.fromBytes(content));
    }

    /** 작업자는 잘못된 URL을 성공으로 간주하면 안 된다. */
    private String requireR2Key(String fileUrl) {
        if (publicUrl == null || publicUrl.isBlank()) {
            throw new IllegalStateException("R2 public URL 설정이 없습니다.");
        }
        String prefix = publicUrl + "/";
        if (fileUrl == null || !fileUrl.startsWith(prefix) || fileUrl.length() == prefix.length()) {
            throw new IllegalArgumentException("설정된 R2 저장소의 파일 URL이 아닙니다.");
        }
        return fileUrl.substring(prefix.length());
    }

    /**
     * 업로드 전에 서버에서 다시 압축하는 파일인지 정한다. 확장자가 아니라 MIME 타입으로 정하며,
     * 그 밖의 파일(WebP 등)은 CPU를 거의 쓰지 않고 그대로 R2로 보낸다.
     */
    public static boolean compressesBeforeUpload(MultipartFile file) {
        String contentType = file.getContentType();
        return "image/jpeg".equals(contentType) || "image/png".equals(contentType);
    }

    /**
     * 이미지 압축 (JPEG/PNG → 품질 90%로 압축)
     */
    private byte[] compressIfImage(MultipartFile file) throws IOException {
        if (!compressesBeforeUpload(file)) {
            return file.getBytes();
        }

        // 원본 크기의 일반 RGB 이미지에는 크기 변환용 복사와 JPEG RGB 복사가 필요 없다.
        // EXIF 읽기·회전은 기존 라이브러리로 처리하고, JPEG 품질은 동일하게 유지한다.
        try (InputStream input = file.getInputStream()) {
            BufferedImage image = readOrientedImage(input);
            BufferedImage jpeg = image;
            try {
                if (!isJpegRgb(image)) {
                    // 투명·회색조·팔레트 이미지에는 기존과 같은 RGB/검은 배경 변환을 적용한다.
                    jpeg = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
                    Graphics2D graphics = jpeg.createGraphics();
                    try { graphics.drawImage(image, 0, 0, null); }
                    finally { graphics.dispose(); }
                }
                var writers = ImageIO.getImageWritersByFormatName("JPEG");
                if (!writers.hasNext()) throw new IOException("JPEG 인코더를 사용할 수 없습니다.");
                ImageWriter writer = writers.next();
                try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                    try (ImageOutputStream encoded = ImageIO.createImageOutputStream(output)) {
                        if (encoded == null) throw new IOException("JPEG 출력 스트림을 만들 수 없습니다.");
                        writer.setOutput(encoded);
                        ImageWriteParam parameters = writer.getDefaultWriteParam();
                        parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                        parameters.setCompressionQuality(0.9f);
                        writer.write(null, new IIOImage(jpeg, null, null), parameters);
                        encoded.flush();
                    }
                    return output.toByteArray();
                } finally { writer.dispose(); }
            } finally {
                if (jpeg != image) jpeg.flush();
                image.flush();
            }
        }
    }

    private BufferedImage readOrientedImage(InputStream input) throws IOException {
        // 같은 ImageSource와 EXIF 필터를 사용하되, 일반 RGB에서 scale(1.0)의 복사는 생략한다.
        var parameters = new ThumbnailParameterBuilder().scale(1.0).useExifOrientation(true)
                .filters(new ArrayList<>()).build();
        var source = new InputStreamImageSource(input);
        source.setThumbnailParameter(parameters);
        BufferedImage image = source.read();
        try {
            if (!isJpegRgb(image)) {
                // 투명·팔레트·회색조 등은 기존 이미지 타입 변환 경로를 유지한다.
                BufferedImage converted = Thumbnails.of(image).scale(1.0).asBufferedImage();
                if (converted != image) image.flush();
                image = converted;
            }
            for (var filter : parameters.getImageFilters()) {
                BufferedImage oriented = filter.apply(image);
                if (oriented != image) image.flush();
                image = oriented;
            }
            return image;
        } catch (RuntimeException | Error failure) {
            image.flush();
            throw failure;
        }
    }

    private boolean isJpegRgb(BufferedImage image) {
        return image.getType() == BufferedImage.TYPE_3BYTE_BGR || image.getType() == BufferedImage.TYPE_INT_RGB;
    }

    /**
     * R2에서 파일 삭제
     */
    public void deleteFile(String fileUrl) {
        if (fileUrl == null || !fileUrl.startsWith(publicUrl)) {
            log.warn("R2 파일 URL 형식이 올바르지 않습니다: {}", fileUrl);
            return;
        }

        String objectName = fileUrl.substring(publicUrl.length() + 1);

        log.info("R2 파일 삭제 시도: {}", objectName);

        DeleteObjectRequest deleteRequest = DeleteObjectRequest.builder()
                .bucket(bucketName)
                .key(objectName)
                .build();

        s3Client.deleteObject(deleteRequest);
        log.info("R2 파일 삭제 완료: {}", objectName);
    }

    public void deleteMapThumbnailFor(String originalUrl) {
        deleteFileStrict(Photo.mapThumbnailObjectUrl(originalUrl));
    }

    /** 작업자는 잘못된 URL을 성공으로 간주하면 안 된다. 기존 삭제 경로와 구분한다. */
    public void deleteFileStrict(String fileUrl) {
        String key = requireR2Key(fileUrl);
        DeleteObjectRequest request = DeleteObjectRequest.builder()
                .bucket(bucketName).key(key)
                .overrideConfiguration(config -> config
                        .apiCallTimeout(Duration.ofSeconds(30))
                        .apiCallAttemptTimeout(Duration.ofSeconds(10)))
                .build();
        try {
            s3Client.deleteObject(request);
        } catch (S3Exception exception) {
            // 이미 없는 개체만 성공으로 취급한다. NoSuchBucket 등 다른 404는 삼키지 않는다.
            if (exception.statusCode() != 404 || exception.awsErrorDetails() == null
                    || !"NoSuchKey".equals(exception.awsErrorDetails().errorCode())) {
                throw exception;
            }
        }
    }
}
