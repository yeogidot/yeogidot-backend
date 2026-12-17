package com.yeogidot.yeogidot.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 사진 업로드 작업을 CPU를 쓰는 작업과 R2 응답만 기다리는 작업으로 나눠 동시 실행 수를 따로 제한한다.
 *
 * <p>JPEG·PNG 압축과 이미지 내용 검사는 CPU를 쓰므로, CPU 1개인 운영 서버에서 동시 실행을 늘려도 빨라지지 않고
 * 메모리만 는다. 압축하지 않는 파일(WebP 등)은 사진 1장 처리 시간 대부분이 R2 응답 대기라 동시 실행을 늘리면 빨라진다.
 * 대신 파일 전체를 메모리에 올려 보내므로, 동시에 처리하는 파일 크기의 합에도 한도를 둔다.
 * 두 줄 모두 대기 중인 사용자끼리 한 장씩 번갈아 처리한다.</p>
 *
 * <p>크기 합계 기본값 150MB는 요청 본문 한도(Nginx 50MB) 안의 가장 큰 파일 3개다. 아주 큰 파일만 몰려도 이전처럼
 * 3장까지만 함께 처리하므로, 메모리 사용이 이전 한도(3장)보다 커지지 않는다.</p>
 */
@Component
public class UploadTaskQueues {

    private static final UploadTaskQueues DEFAULTS =
            new UploadTaskQueues(3, 10, DataSize.ofMegabytes(150));

    private final FairTaskQueue cpuTasks;
    private final FairTaskQueue passthroughUploads;

    public UploadTaskQueues(
            @Value("${app.upload.cpu-concurrency:3}") int cpuConcurrency,
            @Value("${app.upload.passthrough-concurrency:10}") int passthroughConcurrency,
            @Value("${app.upload.passthrough-max-in-flight:150MB}") DataSize passthroughMaxInFlight) {
        cpuTasks = new FairTaskQueue(cpuConcurrency, "photo-upload-");
        passthroughUploads = new FairTaskQueue(passthroughConcurrency, passthroughMaxInFlight.toBytes(),
                "photo-passthrough-");
    }

    /** 스프링 밖에서 만든 서비스(테스트 등)가 쓰는 기본 설정. */
    static UploadTaskQueues defaults() {
        return DEFAULTS;
    }

    /** 압축 여부에 따라 줄을 고른다. 압축하지 않는 파일은 파일 크기를 무게로 쓴다. */
    <T> CompletableFuture<T> submitUpload(Object owner, MultipartFile file, Supplier<T> task) {
        if (GcsService.compressesBeforeUpload(file)) {
            return cpuTasks.submit(owner, task);
        }
        return passthroughUploads.submit(owner, Math.max(0, file.getSize()), task);
    }

    /** 이미지 내용 검사는 이미지를 디코딩하므로 CPU 줄에서 실행한다. */
    <T> CompletableFuture<T> submitCpuTask(Object owner, Supplier<T> task) {
        return cpuTasks.submit(owner, task);
    }
}
