package com.yeogidot.yeogidot.service.r2;

import com.yeogidot.yeogidot.dto.TravelDto;
import com.yeogidot.yeogidot.dto.TravelUpdateRequest;
import com.yeogidot.yeogidot.entity.Photo;
import com.yeogidot.yeogidot.entity.Travel;
import com.yeogidot.yeogidot.entity.TravelDay;
import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.repository.PhotoRepository;
import com.yeogidot.yeogidot.repository.TravelDayRepository;
import com.yeogidot.yeogidot.repository.TravelRepository;
import com.yeogidot.yeogidot.repository.UserRepository;
import com.yeogidot.yeogidot.service.PhotoService;
import com.yeogidot.yeogidot.service.TravelService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 일차나 사진을 지운 뒤 여행의 대표 사진과 기간이 남은 데이터와 맞는지 확인한다.
 */
@SpringJUnitConfig(TravelInfoAfterDeletionIntegrationTest.Config.class)
@TestPropertySource(properties = "app.frontend.base-url=https://frontend.invalid")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TravelInfoAfterDeletionIntegrationTest {
    private static final LocalDate DAY1 = LocalDate.of(2026, 11, 26);
    private static final LocalDate DAY2 = DAY1.plusDays(1);

    @Autowired private TravelService travelService;
    @Autowired private PhotoService photoService;
    @Autowired private TravelRepository travels;
    @Autowired private TravelDayRepository days;
    @Autowired private PhotoRepository photos;
    @Autowired private UserRepository users;
    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    void 대표_사진이_있던_일차를_지우면_남은_사진으로_대표_사진을_정하고_여행_수정이_실패하지_않는다() {
        Fixture fixture = seedTwoDays();

        travelService.deleteTravelDay(fixture.day1Id(), fixture.owner());

        TravelDto.DetailResponse detail = travelService.getTravelDetail(fixture.travelId(), fixture.owner());
        assertThat(detail.getRepresentativePhotoId()).isEqualTo(fixture.day2Photo());
        // 앱의 여행 수정 화면은 상세 응답의 대표 사진 ID를 그대로 다시 보낸다.
        TravelUpdateRequest request = update("제목 변경", List.of(fixture.day2Photo()));
        request.setRepresentativePhotoId(detail.getRepresentativePhotoId());
        assertThatCode(() -> travelService.updateTravel(fixture.travelId(), request, fixture.owner()))
                .doesNotThrowAnyException();
        assertThat(travels.findById(fixture.travelId())).get().extracting(Travel::getTitle).isEqualTo("제목 변경");
    }

    @Test
    void 대표_사진이_없는_일차를_지우면_대표_사진은_그대로다() {
        Fixture fixture = seedTwoDays();

        travelService.deleteTravelDay(fixture.day2Id(), fixture.owner());

        assertThat(travels.findById(fixture.travelId())).get()
                .extracting(Travel::getRepresentativePhotoId).isEqualTo(fixture.day1Photo());
    }

    @Test
    void 마지막_날의_마지막_사진을_지우면_여행_종료일이_앞당겨진다() {
        Fixture fixture = seedTwoDays();

        photoService.deletePhoto(fixture.day2Photo(), fixture.owner().getId());

        assertThat(days.findById(fixture.day2Id())).isEmpty();
        assertPeriod(fixture.travelId(), DAY1, DAY1);
    }

    @Test
    void 첫날의_마지막_사진을_지우면_여행_시작일이_늦춰지고_일차_번호가_당겨진다() {
        Fixture fixture = seedTwoDays();

        photoService.deletePhoto(fixture.day1Photo(), fixture.owner().getId());

        assertThat(days.findById(fixture.day1Id())).isEmpty();
        assertThat(days.findById(fixture.day2Id())).get().extracting(TravelDay::getDayNumber).isEqualTo(1);
        assertPeriod(fixture.travelId(), DAY2, DAY2);
    }

    @Test
    void 일기가_있어_일차가_남으면_여행_기간은_그대로다() {
        Fixture fixture = seedTwoDays();
        travelService.createTravelLog(fixture.day2Id(), new TravelDto.LogRequest("둘째 날 일기"), fixture.owner());

        photoService.deletePhoto(fixture.day2Photo(), fixture.owner().getId());

        assertThat(days.findById(fixture.day2Id())).isPresent();
        assertPeriod(fixture.travelId(), DAY1, DAY2);
    }

    @Test
    void 남은_일차가_없으면_기존_기간을_둔다() {
        Fixture fixture = seedTwoDays();
        photoService.deletePhoto(fixture.day2Photo(), fixture.owner().getId());

        photoService.deletePhoto(fixture.day1Photo(), fixture.owner().getId());

        assertThat(days.findByTravelId(fixture.travelId())).isEmpty();
        assertPeriod(fixture.travelId(), DAY1, DAY1);
    }

    private void assertPeriod(Long travelId, LocalDate start, LocalDate end) {
        Travel travel = travels.findById(travelId).orElseThrow();
        assertThat(travel.getStartDate()).isEqualTo(start);
        assertThat(travel.getEndDate()).isEqualTo(end);
    }

    private TravelUpdateRequest update(String title, List<Long> photoIds) {
        TravelUpdateRequest request = new TravelUpdateRequest();
        request.setTitle(title);
        request.setPhotoIds(photoIds);
        return request;
    }

    /** 1일차 사진(대표 사진)과 2일차 사진이 한 장씩 있는 여행. 2일차는 앱처럼 일차 추가 API로 만든다. */
    private Fixture seedTwoDays() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        Fixture base = transaction.execute(status -> {
            User owner = users.save(User.create(UUID.randomUUID() + "@example.invalid", "test-password"));
            Travel travel = travels.save(Travel.builder().user(owner).title("삭제 여행")
                    .startDate(DAY1).endDate(DAY1).build());
            TravelDay day1 = days.save(TravelDay.builder().travel(travel).dayNumber(1).date(DAY1).build());
            Photo photo = photos.save(photoOn(owner, day1, DAY1));
            travel.updateRepresentativePhoto(photo.getId());
            return new Fixture(travel.getId(), owner, day1.getId(), photo.getId(), null, null);
        });
        Long day2Id = travelService.addTravelDay(base.travelId(), new TravelDto.AddDayRequest(DAY2), base.owner());
        Long day2Photo = transaction.execute(status ->
                photos.save(photoOn(base.owner(), days.findById(day2Id).orElseThrow(), DAY2)).getId());
        assertPeriod(base.travelId(), DAY1, DAY2);
        return new Fixture(base.travelId(), base.owner(), base.day1Id(), base.day1Photo(), day2Id, day2Photo);
    }

    private static Photo photoOn(User owner, TravelDay day, LocalDate date) {
        return Photo.builder().user(owner).travelDay(day).takenAt(LocalDateTime.of(date, LocalTime.NOON))
                .filePath("https://r2-test.invalid/" + UUID.randomUUID() + ".jpg").build();
    }

    private record Fixture(Long travelId, User owner, Long day1Id, Long day1Photo, Long day2Id, Long day2Photo) { }

    @TestConfiguration(proxyBeanMethods = false)
    @Import({R2DeletionTestConfiguration.class, TravelService.class})
    static class Config {
        @Bean(destroyMethod = "shutdown")
        EmbeddedDatabase dataSource() {
            return new EmbeddedDatabaseBuilder().generateUniqueName(true)
                    .setType(EmbeddedDatabaseType.H2).build();
        }
    }
}
