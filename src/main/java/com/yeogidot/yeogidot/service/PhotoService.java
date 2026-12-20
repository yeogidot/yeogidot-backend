package com.yeogidot.yeogidot.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeogidot.yeogidot.dto.PhotoDto;
import com.yeogidot.yeogidot.dto.TravelDto;
import com.yeogidot.yeogidot.entity.*;
import com.yeogidot.yeogidot.exception.BadRequestException;
import com.yeogidot.yeogidot.exception.CommentSelectionRequiredException;
import com.yeogidot.yeogidot.exception.ResourceNotFoundException;
import com.yeogidot.yeogidot.repository.CommentRepository;
import com.yeogidot.yeogidot.repository.PhotoRepository;
import com.yeogidot.yeogidot.repository.TravelDayRepository;
import com.yeogidot.yeogidot.repository.UserRepository;
import com.yeogidot.yeogidot.security.OwnershipValidator;
import com.yeogidot.yeogidot.observability.UploadTiming;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PhotoService {

    private final PhotoRepository photoRepository;
    private final CommentRepository commentRepository;
    private final GcsService gcsService;
    private final GeoCodingService geoCodingService;
    private final ObjectMapper objectMapper;
    private final TravelDayRepository travelDayRepository;
    private final OwnershipValidator ownershipValidator;
    private final R2DeletionTaskService r2DeletionTasks;
    private final UserRepository userRepository;
    // 업로드는 R2 전송이 끝난 뒤 DB 저장만 이 트랜잭션으로 짧게 처리한다.
    private final TransactionOperations transactions;

    @Value("${app.frontend.base-url}")
    private String frontendBaseUrl;

    // 내용 검사·압축(CPU)과 압축 없는 R2 업로드(대기)를 따로 제한한다. 사용자끼리는 한 장씩 번갈아 처리한다.
    private UploadTaskQueues uploadQueues = UploadTaskQueues.defaults();

    @Autowired
    public PhotoService(PhotoRepository photoRepository, CommentRepository commentRepository, GcsService gcsService,
                        GeoCodingService geoCodingService, ObjectMapper objectMapper,
                        TravelDayRepository travelDayRepository, OwnershipValidator ownershipValidator,
                        R2DeletionTaskService r2DeletionTasks, UserRepository userRepository,
                        PlatformTransactionManager transactionManager,
                        ObjectProvider<UploadTaskQueues> uploadQueues) {
        this(photoRepository, commentRepository, gcsService, geoCodingService, objectMapper, travelDayRepository,
                ownershipValidator, r2DeletionTasks, userRepository, new TransactionTemplate(transactionManager));
        // 일부 테스트처럼 PhotoService만 등록한 경우에는 기본 설정을 쓴다.
        this.uploadQueues = uploadQueues.getIfAvailable(UploadTaskQueues::defaults);
    }

    /**
     * 프론트엔드에서 받는 메타데이터 DTO
     */
    @Data
    public static class PhotoMetaDto {
        private String originalName;
        private String takenAt;  // ISO 8601 문자열
        private Double latitude;
        private Double longitude;
    }

    // 허용된 이미지 MIME 타입
    private static final List<String> ALLOWED_MIME_TYPES = List.of(
            "image/jpeg",
            "image/png",
            "image/webp"
    );

    // 허용된 파일 확장자
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            ".jpg", ".jpeg", ".png", ".webp"
    );

    // JPEG, PNG는 업로드할 때 원본 크기 그대로 두 번(내용 검사, 압축) 풀린다. 파일 용량이 작아도 가로세로를 크게 만든
    // 이미지는 풀 때 GB 단위 메모리를 요구할 수 있어, 풀기 전에 파일 머리 부분의 해상도로 거른다.
    // 5,000만 화소는 휴대폰 5,000만 화소 사진(8160×6120)까지 받는 값이다. 앱은 사진을 WebP로 바꿔 올려 이 검사를 거치지 않는다.
    static final long MAX_UPLOAD_PIXELS = 50_000_000L;
    // 16비트 PNG처럼 화소당 바이트가 큰 이미지는 같은 화소 수라도 메모리를 더 쓰므로, 풀었을 때 크기도 제한한다.
    // 압축 단계의 회전이나 RGB 변환으로 같은 크기의 복사본이 한 번 더 생길 수 있어, CPU 작업 3개가 동시에 돌 때
    // 이미지 메모리를 계산상 약 1.2GB(200MB × 2 × 3) 안으로 묶는다(운영 힙 2GB).
    static final long MAX_UPLOAD_DECODED_BYTES = 200L * 1024 * 1024;

    /**
     * 여러 사진 업로드 (여행에 연결하지 않고 독립적으로 저장)
     *
     * <p>R2 전송과 역지오코딩은 수 초가 걸릴 수 있어 트랜잭션 밖에서 실행한다.
     * 트랜잭션 안에서 기다리면 요청마다 DB 연결을 하나씩 붙잡아, 동시 업로드가 연결 풀을 채우고
     * 다른 API까지 멈출 수 있다. 모든 파일이 올라간 뒤 DB 저장만 짧은 트랜잭션으로 처리하고,
     * 저장이나 커밋이 실패하면 올린 파일을 보상 삭제한다.</p>
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<Photo> uploadPhotos(List<MultipartFile> files, String metadataJson, User user) throws IOException {
        long serviceStarted = System.nanoTime();
        try (var timing = UploadTiming.start("upload_service")) {
            List<Photo> result = doUploadPhotos(files, metadataJson, user, serviceStarted);
            timing.success();
            return result;
        }
    }

    private List<Photo> doUploadPhotos(List<MultipartFile> files, String metadataJson, User user,
                                       long serviceStarted) throws IOException {
        try (var timing = UploadTiming.start("validation_total")) {
            validateUploadFiles(files, uploadOwner(user));
            timing.success();
        }

        List<PhotoMetaDto> metaList;
        try (var timing = UploadTiming.start("metadata_parse")) {
            metaList = parseUploadMetadata(files, metadataJson);
            timing.success();
        }

        return processUploadFiles(files, metaList, user, serviceStarted);
    }

    /** 같은 사용자가 여러 요청으로 나눠 올려도 차례를 하나만 받는다. */
    private static Object uploadOwner(User user) {
        return user != null && user.getId() != null ? user.getId() : new Object();
    }

    private void validateUploadFiles(List<MultipartFile> files, Object owner) {
        // 파일 타입 검증 (MIME 타입 + 확장자 + 실제 이미지 내용 검사)
        for (int i = 0; i < files.size(); i++) {
            MultipartFile file = files.get(i);
            try (var ignored = UploadTiming.photo(i + 1)) {
                // 1. 확장자 검사 (1차 관문 - MIME 타입보다 먼저 검사)
                // 이유: 브라우저가 WebP를 application/octet-stream으로 보내는 경우가 있어
                //       MIME 타입만 믿으면 정상 파일도 차단됨. 확장자를 먼저 보고 허용 여부 판단.
                String originalFilename = file.getOriginalFilename();
                String ext = (originalFilename != null && originalFilename.contains("."))
                        ? originalFilename.substring(originalFilename.lastIndexOf('.')).toLowerCase()
                        : "";

                if (!ALLOWED_EXTENSIONS.contains(ext)) {
                    throw new IllegalArgumentException(
                            "허용되지 않는 파일 확장자입니다: " + ext + ". jpg, jpeg, png, webp만 허용됩니다."
                    );
                }

                // 2. MIME 타입 검사 (2차 관문)
                // application/octet-stream은 브라우저가 타입을 특정 못할 때 보내는 기본값 → 확장자로 이미 통과했으면 허용
                String contentType = file.getContentType();
                if (contentType != null
                        && !contentType.equals("application/octet-stream")
                        && !ALLOWED_MIME_TYPES.contains(contentType)) {
                    throw new IllegalArgumentException(
                            "허용되지 않는 파일 형식입니다: " + contentType + ". JPEG, PNG, WebP 파일만 업로드 가능합니다."
                    );
                }

                // 3. 확장자, MIME 타입, 파일 앞부분의 실제 형식이 모두 같은 형식을 가리켜야 한다.
                // 서버 압축 여부는 MIME 타입으로 정하므로(GcsService), 이렇게 해야 서버가 원본 크기로 풀어서 압축하는
                // 파일은 모두 아래의 해상도 검사를 거친다. 예전에는 이름만 .webp로 바꾸면 내용 검사를 건너뛰고도
                // MIME 타입(image/jpeg, image/png)으로 서버 압축을 받을 수 있었다.
                UploadImageFormat expected = UploadImageFormat.ofExtension(ext);
                UploadImageFormat declared = UploadImageFormat.ofContentType(contentType);
                if (declared != null && declared != expected) {
                    throw new IllegalArgumentException(
                            "파일 확장자와 형식 정보가 서로 다릅니다: " + originalFilename + " (" + contentType + ")"
                    );
                }

                // 4. 실제 이미지 내용 검사
                // JPEG, PNG는 내용 검사 작업에서 형식을 확인하고 해상도를 본 뒤 실제로 풀어 본다.
                // WebP는 서버에서 다시 압축하지 않고 그대로 R2에 보내므로(#71) 업로드 때 풀지 않고, 앞부분 형식 표시만 확인한다.
                // 지도 썸네일 작업자가 WebP를 풀 때는 축소해서 읽고 화소 수를 따로 제한한다.
                if (expected == UploadImageFormat.WEBP) {
                    requireFormat(file, detectFormat(file), expected);
                } else {
                    validateImageContents(file, owner, expected);
                }
            }
        }
    }

    private List<PhotoMetaDto> parseUploadMetadata(List<MultipartFile> files, String metadataJson) {
        // JSON 파싱 시도 - 형식 오류는 명확한 예외로 변환
        List<PhotoMetaDto> metaList;
        try {
            metaList = objectMapper.readValue(metadataJson, new TypeReference<>() {
            });
        } catch (JsonProcessingException e) {
            // JSON 파싱 실패 → 400 Bad Request
            throw new IllegalArgumentException(
                    "메타데이터 형식이 올바르지 않습니다. JSON 배열 형식이어야 합니다. " +
                            "예시: [{\"originalName\":\"photo1.jpg\",\"takenAt\":\"2025-11-12T10:00:00\",\"latitude\":35.1584,\"longitude\":129.1603}]",
                    e
            );
        }

        if (files.size() != metaList.size()) {
            throw new IllegalArgumentException("파일 개수와 메타데이터 개수가 일치하지 않습니다.");
        }
        // 범위를 벗어난 좌표는 DB 컬럼(DECIMAL) 저장에 실패해 500이 되거나, 지도에 잘못 찍힌다.
        // 위치는 사진 EXIF에서 읽은 부가 정보라, 사진 한 장의 위치가 깨졌다고 업로드 전체를 막지 않고 위치 없이 저장한다.
        int droppedLocations = 0;
        for (PhotoMetaDto meta : metaList) {
            if (!isValidCoordinate(meta.getLatitude(), 90) || !isValidCoordinate(meta.getLongitude(), 180)) {
                meta.setLatitude(null);
                meta.setLongitude(null);
                droppedLocations++;
            }
        }
        if (droppedLocations > 0) {
            log.warn("범위를 벗어난 위치 정보 {}건은 위치 없이 저장합니다.", droppedLocations);
        }
        return metaList;
    }

    private static boolean isValidCoordinate(Double value, double limit) {
        return value == null || (value >= -limit && value <= limit);
    }

    private List<Photo> processUploadFiles(List<MultipartFile> files, List<PhotoMetaDto> metaList, User user,
                                           long serviceStarted) throws IOException {
        long totalStart = System.currentTimeMillis();
        log.info("===== 사진 업로드 시작: 총 {}장 =====", files.size());

        // R2 업로드 직후 URL을 기록한다. 이후 역지오코딩/파싱이 실패해도 보상 삭제할 수 있다.
        Queue<String> uploadedUrls = new ConcurrentLinkedQueue<>();
        AtomicBoolean compensationInProgress = new AtomicBoolean(false);
        registerUploadRollbackCompensation(uploadedUrls, compensationInProgress);

        // 비동기 병렬처리: R2 업로드 + 카카오 API를 여러 사진에서 동시에 실행
        Object owner = uploadOwner(user);
        List<CompletableFuture<Photo>> futures = new ArrayList<>();

        for (int i = 0; i < files.size(); i++) {
            final int index = i;
            final MultipartFile file = files.get(i);
            final PhotoMetaDto meta = metaList.get(i);
            final UploadTiming.Context requestContext = UploadTiming.current();
            final long submitted = System.nanoTime();

            CompletableFuture<Photo> future = uploadQueues.submitUpload(owner, file, () -> {
                try (var ignored = UploadTiming.bind(requestContext == null ? null : requestContext.photo(index + 1))) {
                    UploadTiming.elapsed("executor_wait", submitted, "STARTED");
                    try {
                        log.info("----- 사진 {}/{} 처리 시작 (병렬) -----", index + 1, files.size());

                        // 1. GCS 업로드 (여러 사진 동시 실행)
                        long gcsStart = System.currentTimeMillis();
                        String gcsUrl = gcsService.uploadFile(file);
                        uploadedUrls.add(gcsUrl);
                        log.info("[{}번] R2 업로드 소요시간: {}ms", index + 1, System.currentTimeMillis() - gcsStart);

                        // 2. 좌표 처리
                        BigDecimal lat = meta.getLatitude() != null
                                ? BigDecimal.valueOf(meta.getLatitude()) : null;
                        BigDecimal lng = meta.getLongitude() != null
                                ? BigDecimal.valueOf(meta.getLongitude()) : null;

                        // 3. 카카오 역지오코딩 (캐싱 적용되어 있어 같은 지역이면 즉시 반환)
                        String region = null;
                        if (lat != null && lng != null) {
                            long kakaoStart = System.currentTimeMillis();
                            try (var timing = UploadTiming.start("geocoding")) {
                                region = geoCodingService.getDistrictFromCoordinates(lat, lng);
                                timing.success();
                            }
                            log.info("[{}번] 카카오 역지오코딩 소요시간: {}ms", index + 1, System.currentTimeMillis() - kakaoStart);
                        }

                        // 4. 촬영 시간 파싱
                        LocalDateTime takenAt = parseTakenAt(meta.getTakenAt());

                        // 5. Photo 엔티티 생성 (DB 저장은 아직 안 함)
                        return Photo.builder()
                                .user(user)
                                .filePath(gcsUrl)
                                .originalName(meta.getOriginalName())
                                .takenAt(takenAt)
                                .latitude(lat)
                                .longitude(lng)
                                .region(region)
                                .build();

                    } catch (IOException e) {
                        throw new RuntimeException(index + 1 + "번 사진 처리 실패", e);
                    }
                }
            });

            futures.add(future);
        }

        // 실패한 Future가 있어도 나머지 Future가 모두 끝날 때까지 기다린다.
        // 그래야 실패를 관찰한 뒤 늦게 업로드되는 R2 파일까지 보상 목록에 포함된다.
        List<Photo> processedPhotos = new ArrayList<>();
        RuntimeException firstFailure = null;

        for (CompletableFuture<Photo> future : futures) {
            try {
                processedPhotos.add(future.join());
            } catch (RuntimeException exception) {
                if (firstFailure == null) {
                    firstFailure = exception;
                }
            }
        }

        if (firstFailure != null) {
            compensateUploadedFiles(uploadedUrls, compensationInProgress);
            throw unwrapAsyncFailure(firstFailure);
        }

        // 모든 비동기 작업이 성공한 경우에만 DB에 저장한다. DB 연결은 이 짧은 트랜잭션 동안만 사용한다.
        List<Photo> savedPhotos;
        try {
            savedPhotos = transactions.execute(status -> savePhotos(processedPhotos, serviceStarted));
        } catch (RuntimeException exception) {
            // 저장·flush·커밋 실패 모두 여기로 온다. 커밋되지 않았으므로 올린 파일을 지운다.
            compensateUploadedFiles(uploadedUrls, compensationInProgress);
            throw exception;
        }

        log.info("===== 사진 업로드 완료: 총 소요시간 {}ms =====", System.currentTimeMillis() - totalStart);

        return savedPhotos;
    }

    private List<Photo> savePhotos(List<Photo> processedPhotos, long serviceStarted) {
        UploadTiming.watchTransaction(serviceStarted);
        List<Photo> savedPhotos = new ArrayList<>();
        try (var timing = UploadTiming.start("db_save_flush")) {
            for (Photo photo : processedPhotos) {
                long dbStart = System.currentTimeMillis();
                Photo saved = photoRepository.save(photo);
                log.info("DB 저장 소요시간: {}ms", System.currentTimeMillis() - dbStart);
                savedPhotos.add(saved);
            }

            // 지연된 SQL 오류를 메서드 안에서 최대한 빨리 확인한다.
            photoRepository.flush();
            timing.success();
        }
        return savedPhotos;
    }

    private void validateImageContents(MultipartFile file, Object owner, UploadImageFormat expected) {
        // 이미 끝난 작업은 결과를 받을 때(get) 인터럽트를 확인하지 않는다. 검사가 먼저 끝나도 인터럽트를 놓치지 않게
        // 작업을 넣기 전에 확인한다.
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("이미지 검증 대기 중 인터럽트");
        }
        UploadTiming.Context context = UploadTiming.current();
        long submitted = System.nanoTime();
        CompletableFuture<Void> validation = uploadQueues.submitCpuTask(owner, () -> {
            try (var ignored = UploadTiming.bind(context)) {
                UploadTiming.elapsed("validation_wait", submitted, "STARTED");
                readImageContents(file, expected);
                return null;
            }
        });
        try {
            validation.get();
        } catch (InterruptedException exception) {
            validation.cancel(false); // 아직 차례가 오지 않았다면 실행하지 않는다.
            Thread.currentThread().interrupt();
            throw new IllegalStateException("이미지 검증 대기 중 인터럽트", exception);
        } catch (ExecutionException exception) {
            throw unwrapAsyncFailure(new CompletionException(exception.getCause()));
        }
    }

    private void readImageContents(MultipartFile file, UploadImageFormat expected) {
        try (var timing = UploadTiming.start("image_validation");
             InputStream input = file.getInputStream();
             ImageInputStream stream = ImageIO.createImageInputStream(input)) {
            if (stream == null) throw invalidImage(file);
            requireFormat(file, UploadImageFormat.detect(readHeader(stream)), expected);
            stream.seek(0);
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw invalidImage(file);
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                checkDecodedSize(file, reader); // 머리 부분만 읽는다. 여기서 거르면 이미지를 풀지 않는다.
                BufferedImage image = reader.read(0);
                image.flush();
            } finally {
                reader.dispose();
            }
            timing.success();
        } catch (IOException exception) {
            throw new IllegalArgumentException("이미지 파일을 읽는 중 오류가 발생했습니다: " + file.getOriginalFilename(), exception);
        }
    }

    private static void checkDecodedSize(MultipartFile file, ImageReader reader) throws IOException {
        long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
        ImageTypeSpecifier rawType = reader.getRawImageType(0);
        int bitsPerPixel = rawType == null ? 32 : Arrays.stream(rawType.getSampleModel().getSampleSize()).sum();
        // 압축 단계에서 화소당 4바이트 RGB 이미지로 바꿀 수 있어 최소 4바이트로 계산한다.
        long bytesPerPixel = Math.max(4, (bitsPerPixel + 7) / 8);
        if (pixels > MAX_UPLOAD_PIXELS || pixels * bytesPerPixel > MAX_UPLOAD_DECODED_BYTES) {
            throw new IllegalArgumentException("이미지 해상도가 너무 큽니다: " + file.getOriginalFilename()
                    + ". 한 장에 최대 5,000만 화소까지 올릴 수 있고, 16비트 이미지는 그 절반 정도까지입니다.");
        }
    }

    private static void requireFormat(MultipartFile file, UploadImageFormat actual, UploadImageFormat expected) {
        if (actual == null) throw invalidImage(file);
        if (actual != expected) {
            throw new IllegalArgumentException(
                    "파일 확장자와 실제 이미지 형식이 다릅니다: " + file.getOriginalFilename() + " (실제 " + actual + ")");
        }
    }

    private static byte[] readHeader(ImageInputStream stream) throws IOException {
        byte[] header = new byte[UploadImageFormat.HEADER_BYTES];
        int length = 0;
        while (length < header.length) {
            int read = stream.read(header, length, header.length - length);
            if (read < 0) break;
            length += read;
        }
        return Arrays.copyOf(header, length);
    }

    private static UploadImageFormat detectFormat(MultipartFile file) {
        try (InputStream input = file.getInputStream()) {
            return UploadImageFormat.detect(input.readNBytes(UploadImageFormat.HEADER_BYTES));
        } catch (IOException exception) {
            throw new IllegalArgumentException("이미지 파일을 읽는 중 오류가 발생했습니다: " + file.getOriginalFilename(), exception);
        }
    }

    private static IllegalArgumentException invalidImage(MultipartFile file) {
        return new IllegalArgumentException(
                "유효하지 않은 이미지 파일입니다: " + file.getOriginalFilename() + ". 실제 이미지 데이터가 아닙니다.");
    }

    private void registerUploadRollbackCompensation(
            Queue<String> uploadedUrls,
            AtomicBoolean compensationInProgress
    ) {
        if (!TransactionSynchronizationManager.isSynchronizationActive() ||
                !TransactionSynchronizationManager.isActualTransactionActive()) {
            return;
        }

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != TransactionSynchronization.STATUS_COMMITTED) {
                    compensateUploadedFiles(uploadedUrls, compensationInProgress);
                }
            }
        });
    }

    /** 즉시 지우지 못한 파일은 R2 삭제 작업으로 넘겨 작업자가 재시도하게 한다. */
    private void enqueueUndeletedUploads(Queue<String> uploadedUrls) {
        List<String> remaining = new ArrayList<>(uploadedUrls);
        if (remaining.isEmpty()) {
            return;
        }
        try {
            r2DeletionTasks.enqueueOrphans(remaining);
            uploadedUrls.removeAll(remaining);
            log.info("R2 업로드 보상 삭제 작업 등록: {}개", remaining.size());
        } catch (RuntimeException exception) {
            // DB까지 실패하면 등록할 곳이 없다. URL을 로그로 남겨 수동 정리할 수 있게 한다.
            log.error("R2 업로드 보상 삭제 작업 등록 실패 - 수동 정리 필요: {}", remaining, exception);
        }
    }

    private void compensateUploadedFiles(
            Queue<String> uploadedUrls,
            AtomicBoolean compensationInProgress
    ) {
        if (uploadedUrls.isEmpty() || !compensationInProgress.compareAndSet(false, true)) {
            return;
        }

        try {
            List<String> urlsToDelete = new ArrayList<>(uploadedUrls);
            log.warn("R2 업로드 보상 삭제 시작 - 대상: {}개", urlsToDelete.size());

            for (String fileUrl : urlsToDelete) {
                try {
                    gcsService.deleteFile(fileUrl);
                    uploadedUrls.remove(fileUrl);
                    log.info("🗑️ R2 업로드 보상 삭제: {}", fileUrl);
                } catch (Exception deleteException) {
                    log.warn("R2 업로드 보상 삭제 실패 - 삭제 작업으로 등록: {}", fileUrl, deleteException);
                }
            }
            enqueueUndeletedUploads(uploadedUrls);
        } finally {
            compensationInProgress.set(false);
        }
    }

    private RuntimeException unwrapAsyncFailure(RuntimeException exception) {
        Throwable cause = exception.getCause();
        if (cause instanceof RuntimeException runtimeException) {
            return runtimeException;
        }
        return exception;
    }

    /**
     * 타임존 정보가 포함된 날짜 문자열을 LocalDateTime으로 변환
     */
    private LocalDateTime parseTakenAt(String takenAtStr) {
        if (takenAtStr == null || takenAtStr.isBlank()) {
            return null;
        }
        try {
            // 타임존 정보가 있는 경우 (예: 2024-08-02T22:38:06+09:00)
            if (takenAtStr.contains("+") || takenAtStr.endsWith("Z")) {
                return ZonedDateTime.parse(takenAtStr).toLocalDateTime();
            }
            // 타임존 정보가 없는 경우 (예: 2025-11-12T10:00:00)
            return LocalDateTime.parse(takenAtStr);
        } catch (Exception e) {
            throw new IllegalArgumentException("잘못된 날짜 형식입니다: " + takenAtStr, e);
        }
    }

    /**
     * 지도 마커 조회 기능
     */
    @Transactional(readOnly = true)
    public List<PhotoDto> getMyMapPhotos(Long userId) {
        return photoRepository.findAllByUserId(userId).stream()
                .map(photo -> PhotoDto.builder()
                        .photoId(photo.getId())
                        .latitude(photo.getLatitude())
                        .longitude(photo.getLongitude())
                        .thumbnailUrl(photo.getThumbnailPath() != null ? photo.getThumbnailPath() : photo.getFilePath())
                        .build())
                .collect(Collectors.toList());
    }

    @Transactional
    public Long createComment(Long photoId, TravelDto.CommentCreateRequest request, User user) {
        validateCommentContent(request);
        // 댓글 저장도 작성자 FK를 사용하므로 사진 행보다 작성자 행을 먼저 잠근다.
        userRepository.lockForTravelMutation(user.getId());
        Photo photo = photoRepository.findByIdForCommentMutation(photoId)
                .filter(candidate -> canCreateComment(candidate, user, request.getShareToken()))
                .orElseThrow(() -> new ResourceNotFoundException("댓글을 작성할 수 있는 사진", photoId));

        Comment cment = Comment.builder()
                .photo(photo)
                .writer(user)
                .content(request.getContent())
                .build();

        return commentRepository.save(cment).getId();
    }

    private boolean canCreateComment(Photo photo, User user, String shareToken) {
        if (photo.getUser().getId().equals(user.getId())) {
            return true;
        }
        if (shareToken == null || shareToken.isBlank()) {
            return false;
        }

        TravelDay day = photo.getTravelDay();
        Travel travel = day != null ? day.getTravel() : null;
        return travel != null && (frontendBaseUrl + "/share/" + shareToken).equals(travel.getShareUrl());
    }

    // 댓글 ID와 사진 ID를 함께 확인해 다른 사진의 댓글을 변경하지 못하게 한다.
    @Transactional
    public void updateComment(Long photoId, Long commentId, TravelDto.CommentRequest request, User user) {
        validateCommentContent(request);
        Comment comment = findComment(photoId, commentId);
        validateCommentWriter(comment, user);
        comment.updateContent(request.getContent());
    }

    @Transactional
    public void deleteComment(Long photoId, Long commentId, User user) {
        Comment comment = findComment(photoId, commentId);
        validateCommentDeletion(comment, user);
        commentRepository.delete(comment);
    }

    // 구버전 API: 댓글이 정확히 하나일 때만 수정한다.
    @Transactional
    public void updateCommentByPhotoId(Long photoId, TravelDto.CommentRequest request, User user) {
        validateCommentContent(request);
        Comment comment = findSingleLegacyComment(photoId);
        validateCommentWriter(comment, user);
        comment.updateContent(request.getContent());
    }

    // 구버전 API: 여러 댓글 중 임의의 댓글을 삭제하지 않는다.
    @Transactional
    public void deleteCommentByPhotoId(Long photoId, User user) {
        Comment comment = findSingleLegacyComment(photoId);
        validateCommentDeletion(comment, user);
        commentRepository.delete(comment);
    }

    private Comment findComment(Long photoId, Long commentId) {
        return commentRepository.findByIdAndPhotoId(commentId, photoId)
                .orElseThrow(() -> new ResourceNotFoundException("댓글", commentId));
    }

    private Comment findSingleLegacyComment(Long photoId) {
        // 등록과 같은 사진 잠금을 사용해 단건 확인 도중 두 번째 댓글이 들어오지 않게 한다.
        photoRepository.findByIdForCommentMutation(photoId)
                .orElseThrow(() -> new IllegalArgumentException("해당 사진에 댓글이 존재하지 않습니다."));
        List<Comment> comments = commentRepository.findTop2ByPhotoIdOrderByIdAsc(photoId);
        if (comments.isEmpty()) {
            throw new IllegalArgumentException("해당 사진에 댓글이 존재하지 않습니다.");
        }
        if (comments.size() > 1) {
            throw new CommentSelectionRequiredException();
        }
        return comments.getFirst();
    }

    private void validateCommentWriter(Comment comment, User user) {
        if (!comment.isWrittenBy(user.getId())) {
            throw new SecurityException("본인의 댓글만 수정할 수 있습니다.");
        }
    }

    private void validateCommentDeletion(Comment comment, User user) {
        boolean isWriter = comment.isWrittenBy(user.getId());
        boolean isPhotoOwner = comment.getPhoto().getUser().getId().equals(user.getId());
        if (!isWriter && !isPhotoOwner) {
            throw new SecurityException("댓글을 삭제할 권한이 없습니다.");
        }
    }

    private void validateCommentContent(TravelDto.CommentRequest request) {
        if (request == null || request.getContent() == null || request.getContent().isBlank()) {
            throw new BadRequestException("댓글 내용을 입력해주세요.");
        }
    }

    /**
     * 사진 상세 정보 조회
     */
    @Transactional(readOnly = true)
    public Photo getPhotoDetail(Long photoId) {
        return photoRepository.findById(photoId)
                .orElseThrow(() -> new IllegalArgumentException("해당 사진이 존재하지 않습니다. id=" + photoId));
    }

    /**
     * 모든 사진 조회
     */
    @Transactional(readOnly = true)
    public List<Photo> getAllPhotos() {
        return photoRepository.findAll();
    }

    /**
     * 본인 사진만 조회
     */
    @Transactional(readOnly = true)
    public List<Photo> getMyPhotos(Long userId) {
        return photoRepository.findByUserId(userId);
    }

    /**
     * 특정 사진 조회
     */
    @Transactional(readOnly = true)
    public Photo getPhotoById(Long id) {
        return photoRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("사진을 찾을 수 없습니다. ID: " + id));
    }

    @Transactional(readOnly = true)
    public Photo getPhotoById(Long id, Long currentUserId) {
        Photo photo = getPhotoById(id);
        ownershipValidator.validatePhotoOwner(
                photo,
                currentUserId,
                "해당 사진을 조회할 권한이 없습니다."
        );
        return photo;
    }

    /// 사진 삭제 기능
    @Transactional
    public Long deletePhoto(Long photoId, Long currentUserId) {
        userRepository.lockForTravelMutation(currentUserId);

        Photo photo = photoRepository.findById(photoId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 사진입니다."));

        // 권한 검증
        ownershipValidator.validatePhotoOwner(photo, currentUserId, "사진 삭제 권한이 없습니다.");

        // 삭제 전 소속 TravelDay 기억
        TravelDay travelDay = photo.getTravelDay();
        Travel travel = (travelDay != null) ? travelDay.getTravel() : null;

        // 대표 사진 처리
        if (travelDay != null && travel != null && travel.getRepresentativePhotoId() != null &&
                travel.getRepresentativePhotoId().equals(photoId)) {
            travel.updateRepresentativePhoto(null);
        }

        // DB 삭제 후에도 사용할 수 있도록 R2 URL을 미리 보관한다.
        String fileUrlToDelete = photo.getFilePath();

        // DB 삭제
        photoRepository.delete(photo);
        photoRepository.flush(); // 즉시 DELETE 실행

        // 빈 일차 처리: 사진 삭제 후 해당 일차에 사진도 일기도 없으면 일차 삭제 + dayNumber 재정렬
        // 일기는 일차에 cascade로 묶여 있어서, 일기가 있는 일차를 지우면 일기도 함께 지워진다.
        if (travelDay != null) {
            long remainingCount = photoRepository.countByTravelDayId(travelDay.getId());
            if (remainingCount == 0 && travelDay.getTravelLogs().isEmpty()) {
                travelDayRepository.delete(travelDay);
                travelDayRepository.flush();

                // dayNumber 재정렬
                List<TravelDay> days = travelDayRepository.findByTravelIdOrderByDayNumber(travel.getId());
                for (int i = 0; i < days.size(); i++) {
                    days.get(i).updateDayNumber(i + 1);
                }

                // 첫날이나 마지막 날이 지워졌을 수 있어 남은 일차로 여행 기간을 다시 정한다.
                // 남은 일차가 없으면 일차 삭제와 같게 기존 기간을 둔다.
                if (!days.isEmpty()) {
                    travel.updateDates(
                            days.stream().map(TravelDay::getDate).min(Comparator.naturalOrder()).orElseThrow(),
                            days.stream().map(TravelDay::getDate).max(Comparator.naturalOrder()).orElseThrow());
                }
            }
        }

        // 대표사진을 지웠으면 남은 사진 중 하나로 다시 정한다.
        RepresentativePhotos.fillIfMissing(travel, photoRepository);

        // 사진 삭제와 작업 저장이 함께 커밋/롤백된다. 실제 R2 삭제는 작업자가 수행한다.
        r2DeletionTasks.enqueue(fileUrlToDelete);

        return photoId;
    }

    /**
     * 촬영 시간 수정 기능
     */
    @Transactional
    public void updateTakenAt(Long photoId, LocalDateTime newTakenAt, User user) {
        userRepository.lockForTravelMutation(user.getId());
        Photo photo = photoRepository.findById(photoId)
                .orElseThrow(() -> new IllegalArgumentException("사진이 존재하지 않습니다."));

        // 권한 검증
        ownershipValidator.validatePhotoOwner(
                photo,
                user.getId(),
                "촬영 시간을 수정할 권한이 없습니다."
        );

        photo.updateTakenAt(newTakenAt);
        synchronizeTravelDayWithTakenAt(photo);
    }

    /**
     * 사진을 특정 날짜로 이동
     */
    @Transactional
    public void movePhotoToDay(Long photoId, Long dayId, Long currentUserId) {
        userRepository.lockForTravelMutation(currentUserId);
        // 사진 조회
        Photo photo = photoRepository.findById(photoId)
                .orElseThrow(() -> new IllegalArgumentException("사진이 존재하지 않습니다."));

        // 목적지 TravelDay 조회
        TravelDay targetDay = travelDayRepository.findById(dayId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 날짜입니다."));

        // 권한 검증: photo.getUser()로 직접 소유자 확인 (TravelDay 여부 무관)
        ownershipValidator.validatePhotoOwner(
                photo,
                currentUserId,
                "사진을 이동할 권한이 없습니다."
        );

        ownershipValidator.validateTravelDayOwner(
                targetDay,
                currentUserId,
                "해당 여행에 사진을 추가할 권한이 없습니다."
        );

        Travel sourceTravel = photo.getTravelDay() != null ? photo.getTravelDay().getTravel() : null;

        // 사진 이동
        photo.setTravelDay(targetDay);
        RepresentativePhotos.afterMove(photoId, sourceTravel, targetDay.getTravel(), photoRepository);
    }

    /**
     * 사진 정보 통합 수정 (PATCH)
     * - null이 아닌 필드만 수정됨
     */
    @Transactional
    public void updatePhoto(Long photoId, com.yeogidot.yeogidot.dto.PhotoUpdateRequest request, User user) {
        userRepository.lockForTravelMutation(user.getId());
        Photo photo = photoRepository.findById(photoId)
                .orElseThrow(() -> new IllegalArgumentException("사진이 존재하지 않습니다."));

        // 권한 검증
        ownershipValidator.validatePhotoOwner(
                photo,
                user.getId(),
                "사진을 수정할 권한이 없습니다."
        );

        TravelDay originalDay = photo.getTravelDay();

        // 촬영 시간 수정
        if (request.getTakenAt() != null) {
            photo.updateTakenAt(request.getTakenAt());
        }

        // 여행 일차 이동
        if (request.getDayId() != null) {
            TravelDay targetDay = travelDayRepository.findById(request.getDayId())
                    .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 날짜입니다."));

            // 목적지 여행의 소유자 확인
            ownershipValidator.validateTravelDayOwner(
                    targetDay,
                    user.getId(),
                    "해당 여행에 사진을 추가할 권한이 없습니다."
            );

            photo.setTravelDay(targetDay);
            RepresentativePhotos.afterMove(photoId, originalDay != null ? originalDay.getTravel() : null,
                    targetDay.getTravel(), photoRepository);
        }

        // 위치 정보 수정
        if (request.getLatitude() != null && request.getLongitude() != null) {
            BigDecimal lat = BigDecimal.valueOf(request.getLatitude());
            BigDecimal lng = BigDecimal.valueOf(request.getLongitude());
            photo.updateLocation(lat, lng);

            // 지역 정보 업데이트는 실패해도 나머지 수정은 정상 처리
            try {
                String newRegion = geoCodingService.getDistrictFromCoordinates(lat, lng);
                photo.updateRegion(newRegion);
            } catch (Exception e) {
                log.warn("⚠️ 위치 수정 중 지역 정보 업데이트 실패 (위치 수정은 정상 처리): {}", e.getMessage());
            }
        }

        if (request.getTakenAt() != null) {
            synchronizeTravelDayWithTakenAt(photo);
            if (originalDay != null && request.getDayId() != null
                    && !originalDay.getId().equals(photo.getTravelDay().getId())) {
                reconcileDayAfterExplicitMove(originalDay);
            }
        }
    }

    private void reconcileDayAfterExplicitMove(TravelDay originalDay) {
        // The selected day may belong to another travel, so refresh the original travel separately.
        photoRepository.flush();
        List<Photo> remaining = photoRepository.findByTravelDay(originalDay);
        if (remaining.isEmpty() && originalDay.getTravelLogs().isEmpty()) {
            travelDayRepository.delete(originalDay);
            travelDayRepository.flush();
        } else {
            updateDayRegionFromStoredPhotos(originalDay, remaining);
        }

        Travel travel = originalDay.getTravel();
        List<TravelDay> days = new ArrayList<>(travelDayRepository.findByTravelId(travel.getId()));
        days.removeIf(day -> day.getId().equals(originalDay.getId())
                && remaining.isEmpty() && originalDay.getTravelLogs().isEmpty());
        days.sort(Comparator.comparing(TravelDay::getDate).thenComparing(TravelDay::getId));
        for (int i = 0; i < days.size(); i++) {
            days.get(i).updateDayNumber(i + 1);
        }
        travel.updateDates(
                days.isEmpty() ? null : days.getFirst().getDate(),
                days.isEmpty() ? null : days.getLast().getDate());
    }

    private void synchronizeTravelDayWithTakenAt(Photo photo) {
        TravelDay sourceDay = photo.getTravelDay();
        if (sourceDay == null || photo.getTakenAt() == null) {
            return;
        }

        LocalDate captureDate = photo.getTakenAt().toLocalDate();
        if (captureDate.equals(sourceDay.getDate())) {
            return;
        }

        Travel travel = sourceDay.getTravel();
        List<TravelDay> days = new ArrayList<>(travelDayRepository.findByTravelId(travel.getId()));
        TravelDay targetDay = days.stream()
                .filter(day -> captureDate.equals(day.getDate()))
                .findFirst()
                .orElse(null);
        List<Photo> sourcePhotos = photoRepository.findByTravelDay(sourceDay);
        boolean deleteSourceDay = false;

        if (targetDay == null && sourcePhotos.size() == 1) {
            // Keep the photo and its diary together when their only day's date changes.
            sourceDay.updateDate(captureDate);
        } else {
            List<Photo> targetPhotos;
            if (targetDay == null) {
                targetDay = travelDayRepository.save(TravelDay.builder()
                        .travel(travel)
                        .dayNumber(days.size() + 1)
                        .date(captureDate)
                        .build());
                days.add(targetDay);
                targetPhotos = new ArrayList<>();
            } else {
                targetPhotos = photoRepository.findByTravelDay(targetDay);
            }

            photo.setTravelDay(targetDay);
            targetPhotos.add(photo);
            updateDayRegionFromStoredPhotos(targetDay, targetPhotos);

            sourcePhotos.removeIf(existing -> existing.getId().equals(photo.getId()));
            if (sourcePhotos.isEmpty() && sourceDay.getTravelLogs().isEmpty()) {
                deleteSourceDay = true;
                days.removeIf(day -> day.getId().equals(sourceDay.getId()));
            } else {
                updateDayRegionFromStoredPhotos(sourceDay, sourcePhotos);
            }
        }

        days.sort(Comparator.comparing(TravelDay::getDate).thenComparing(TravelDay::getId));
        for (int i = 0; i < days.size(); i++) {
            days.get(i).updateDayNumber(i + 1);
        }
        travel.updateDates(days.getFirst().getDate(), days.getLast().getDate());

        if (deleteSourceDay) {
            // Persist the new photo relation and travel metadata before cascading deletion.
            photoRepository.flush();
            travelDayRepository.delete(sourceDay);
            travelDayRepository.flush();
        }
    }

    private void updateDayRegionFromStoredPhotos(TravelDay day, List<Photo> photos) {
        Map<String, Long> counts = photos.stream()
                .map(Photo::getRegion)
                .filter(region -> region != null && !region.isBlank())
                .map(region -> {
                    String[] parts = region.trim().split("\\s+", 2);
                    return parts.length == 2 ? parts[1] : parts[0];
                })
                .collect(Collectors.groupingBy(region -> region, Collectors.counting()));
        String region = counts.entrySet().stream()
                .max(Comparator.<Map.Entry<String, Long>>comparingLong(Map.Entry::getValue)
                        .thenComparing(Map.Entry::getKey))
                .map(Map.Entry::getKey)
                .orElse(null);
        day.updateDayRegion(region);
    }
}
