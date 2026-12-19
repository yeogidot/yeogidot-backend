package com.yeogidot.yeogidot.service;

/**
 * 업로드 파일의 실제 이미지 형식.
 *
 * <p>확장자와 Content-Type은 클라이언트가 정하는 값이라 그대로 믿지 않고, 파일 앞부분의 형식 표시로 확인한다.</p>
 */
enum UploadImageFormat {
    JPEG, PNG, WEBP;

    /** 형식을 판별하는 데 읽는 앞부분 바이트 수 */
    static final int HEADER_BYTES = 16;

    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

    /** 파일 앞부분으로 형식을 정한다. 셋 중 어느 것도 아니면 null. */
    static UploadImageFormat detect(byte[] header) {
        if (header.length >= 3 && (header[0] & 0xFF) == 0xFF && (header[1] & 0xFF) == 0xD8 && (header[2] & 0xFF) == 0xFF) {
            return JPEG;
        }
        if (startsWith(header, 0, PNG_SIGNATURE)) {
            return PNG;
        }
        // RIFF 컨테이너 안의 WEBP, 그 뒤 첫 청크가 VP8(손실), VP8L(무손실), VP8X(확장) 중 하나
        if (header.length >= 16 && startsWith(header, 0, ascii("RIFF")) && startsWith(header, 8, ascii("WEBP"))
                && startsWith(header, 12, ascii("VP8")) && (header[15] == ' ' || header[15] == 'L' || header[15] == 'X')) {
            return WEBP;
        }
        return null;
    }

    /** 허용한 확장자(.jpg, .jpeg, .png, .webp)가 뜻하는 형식 */
    static UploadImageFormat ofExtension(String extension) {
        return switch (extension) {
            case ".jpg", ".jpeg" -> JPEG;
            case ".png" -> PNG;
            case ".webp" -> WEBP;
            default -> null;
        };
    }

    /** Content-Type이 뜻하는 형식. 형식을 알려 주지 않는 값(없음, application/octet-stream)이면 null. */
    static UploadImageFormat ofContentType(String contentType) {
        if (contentType == null) return null;
        return switch (contentType) {
            case "image/jpeg" -> JPEG;
            case "image/png" -> PNG;
            case "image/webp" -> WEBP;
            default -> null;
        };
    }

    private static boolean startsWith(byte[] data, int offset, byte[] expected) {
        if (data.length < offset + expected.length) return false;
        for (int i = 0; i < expected.length; i++) {
            if (data[offset + i] != expected[i]) return false;
        }
        return true;
    }

    private static byte[] ascii(String text) {
        return text.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }
}
