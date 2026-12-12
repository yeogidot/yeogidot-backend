package com.yeogidot.yeogidot.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * 한 번의 업로드 요청에 담을 수 있는 사진 수를 정한다.
 *
 * Tomcat은 요청당 multipart 파트 수를 기본 50개로 제한한다. 사진 업로드는 사진마다 파트 1개에 메타데이터 파트 1개가
 * 더해지므로, 이 값이 없으면 사진 50장부터 요청이 거부된다. 운영 설정 파일은 저장소 밖에 있어서, 배포되는 코드에 기본값을 둔다.
 * 파트 수 한도는 파트를 대량으로 보내는 요청으로부터 서버를 보호하는 장치이므로 무제한으로 두지 않는다.
 */
@Component
public class UploadLimitConfig implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    public static final String MAX_PHOTOS_PROPERTY = "${app.upload.max-photos-per-request:100}";

    /** 사진 파트 외에 함께 오는 파트 수(metadata). */
    static final int NON_PHOTO_PARTS = 1;

    private final int maxPhotosPerRequest;

    public UploadLimitConfig(@Value(MAX_PHOTOS_PROPERTY) int maxPhotosPerRequest) {
        if (maxPhotosPerRequest < 1) {
            throw new IllegalArgumentException("app.upload.max-photos-per-request must be positive");
        }
        this.maxPhotosPerRequest = maxPhotosPerRequest;
    }

    public int maxPhotosPerRequest() {
        return maxPhotosPerRequest;
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addConnectorCustomizers(connector -> connector.setMaxPartCount(maxPhotosPerRequest + NON_PHOTO_PARTS));
    }
}
