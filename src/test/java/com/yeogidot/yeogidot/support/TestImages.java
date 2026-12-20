package com.yeogidot.yeogidot.support;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** 업로드 테스트용 이미지 바이트 */
public final class TestImages {

    private TestImages() {
    }

    /**
     * 앞부분의 형식 표시(RIFF, WEBP, VP8)만 맞춘 WebP 바이트.
     * 업로드는 WebP를 풀지 않고 그대로 보내므로, 업로드 경로 테스트에는 이 정도로 충분하다. 실제로 풀 수 있는 이미지는 아니다.
     */
    public static byte[] webp(int length) {
        if (length < 16) throw new IllegalArgumentException("WebP 형식 표시에 16바이트가 필요합니다.");
        ByteBuffer bytes = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put(ascii("RIFF")).putInt(length - 8).put(ascii("WEBP")).put(ascii("VP8 "));
        return bytes.array();
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }
}
