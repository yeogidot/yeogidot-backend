package com.yeogidot.yeogidot.service;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.util.unit.DataSize;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class UploadTaskQueuesTest {

    private final UploadTaskQueues queues = new UploadTaskQueues(3, 10, DataSize.ofMegabytes(100));

    @Test
    void 서버가_압축하는_JPEG와_PNG는_CPU_줄에서_처리한다() throws Exception {
        assertThat(threadFor("a.jpg", "image/jpeg")).startsWith("photo-upload-");
        assertThat(threadFor("a.png", "image/png")).startsWith("photo-upload-");
    }

    @Test
    void 압축하지_않는_파일은_확장자와_상관없이_대기_줄에서_처리한다() throws Exception {
        assertThat(threadFor("a.webp", "image/webp")).startsWith("photo-passthrough-");
        // 브라우저가 타입을 모를 때 보내는 값이면 서버가 압축하지 않으므로 대기 줄로 간다.
        assertThat(threadFor("a.jpg", "application/octet-stream")).startsWith("photo-passthrough-");
    }

    @Test
    void 이미지_내용_검사는_CPU_줄에서_처리한다() throws Exception {
        String thread = queues.submitCpuTask("a", () -> Thread.currentThread().getName()).get(5, TimeUnit.SECONDS);
        assertThat(thread).startsWith("photo-upload-");
    }

    private String threadFor(String name, String contentType) throws Exception {
        MockMultipartFile file = new MockMultipartFile("files", name, contentType, new byte[]{1, 2, 3});
        return queues.submitUpload("a", file, () -> Thread.currentThread().getName()).get(5, TimeUnit.SECONDS);
    }
}
