package com.yeogidot.yeogidot.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashSet;
//여행 엔티티

@Entity
@Getter
@Builder
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "travel")
public class Travel extends BaseTimeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "travel_id")
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(nullable = false)
    private String title;

    @Column(name = "trv_region")
    private String trvRegion;

    @Column(name = "start_date")
    private LocalDate startDate;

    @Column(name = "end_date")
    private LocalDate endDate;

    @Column(name = "representative_photo_id")
    private Long representativePhotoId;

    public static final String SHARE_PATH = "/share/";

    // 공유 링크 토큰. 예전에는 프론트 주소까지 붙인 전체 URL을 저장해서 컬럼 이름이 share_url이고,
    // 그때 만든 행에는 지금도 전체 URL이 남아 있다. 토큰은 getShareToken()으로 꺼낸다.
    @Column(name = "share_url")
    private String shareToken;

    @OneToMany(mappedBy = "travel", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("date ASC")
    @Builder.Default
    private Set<TravelDay> travelDays = new LinkedHashSet<>();

    public void addDay(TravelDay day) {
        this.travelDays.add(day);
        day.setTravel(this);
    }

    // 대표 사진 수정 메서드
    public void updateRepresentativePhoto(Long photoId) {
        this.representativePhotoId = photoId;
    }
    
    // 여행 제목 수정 메서드
    public void updateTitle(String title) {
        this.title = title;
    }

    // 여행 날짜 업데이트 메서드
    public void updateDates(LocalDate startDate, LocalDate endDate) {
        this.startDate = startDate;
        this.endDate = endDate;
    }

    // 예전 형식(전체 URL)으로 저장된 행이어도 /share/ 뒤의 토큰만 돌려준다.
    public String getShareToken() {
        if (shareToken == null) {
            return null;
        }
        int at = shareToken.lastIndexOf(SHARE_PATH);
        return at < 0 ? shareToken : shareToken.substring(at + SHARE_PATH.length());
    }

    public boolean hasLegacyShareUrl() {
        return shareToken != null && shareToken.contains(SHARE_PATH);
    }

    public void updateShareToken(String shareToken) {
        this.shareToken = shareToken;
    }
    
    // 여행 지역 업데이트 메서드
    public void updateTrvRegion(String trvRegion) {
        this.trvRegion = trvRegion;
    }
}