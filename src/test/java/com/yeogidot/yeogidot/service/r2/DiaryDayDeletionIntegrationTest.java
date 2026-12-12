package com.yeogidot.yeogidot.service.r2;

import com.yeogidot.yeogidot.dto.TravelDto;
import com.yeogidot.yeogidot.dto.TravelUpdateRequest;
import com.yeogidot.yeogidot.entity.Photo;
import com.yeogidot.yeogidot.entity.Travel;
import com.yeogidot.yeogidot.entity.TravelDay;
import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.repository.PhotoRepository;
import com.yeogidot.yeogidot.repository.TravelDayRepository;
import com.yeogidot.yeogidot.repository.TravelLogRepository;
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
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 사진이 없어진 일차를 정리할 때 사용자가 쓴 일기가 함께 지워지는지 확인한다.
 * TravelDay → TravelLog는 cascade ALL + orphanRemoval 이라 일차가 지워지면 일기도 지워진다.
 */
@SpringJUnitConfig(DiaryDayDeletionIntegrationTest.Config.class)
@TestPropertySource(properties = "app.frontend.base-url=https://frontend.invalid")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DiaryDayDeletionIntegrationTest {
    private static final LocalDate DAY1 = LocalDate.of(2026, 11, 26);
    private static final LocalDate DAY2 = DAY1.plusDays(1);

    @Autowired private TravelService travelService;
    @Autowired private PhotoService photoService;
    @Autowired private TravelRepository travels;
    @Autowired private TravelDayRepository days;
    @Autowired private PhotoRepository photos;
    @Autowired private TravelLogRepository logs;
    @Autowired private UserRepository users;
    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    void 일차를_추가해_일기만_쓴_뒤_여행을_수정해도_일기가_남는다() {
        Fixture fixture = seed();
        Long addedDayId = travelService.addTravelDay(fixture.travelId(), new TravelDto.AddDayRequest(DAY2), fixture.owner());
        Long logId = travelService.createTravelLog(addedDayId, new TravelDto.LogRequest("사진 없이 쓴 둘째 날 일기"), fixture.owner());

        // 앱의 여행 수정 화면은 제목만 바꿔도 현재 사진 목록을 함께 보낸다.
        travelService.updateTravel(fixture.travelId(), update("제목만 변경", List.of(fixture.day1Photo())), fixture.owner());

        assertThat(logs.existsById(logId)).isTrue();
        assertThat(days.findById(addedDayId)).get().extracting(TravelDay::getDayNumber).isEqualTo(2);
        assertThat(travels.findById(fixture.travelId())).get().extracting(Travel::getEndDate).isEqualTo(DAY2);
    }

    @Test
    void 여행_수정에서_일차의_사진을_모두_빼도_그날_일기는_남는다() {
        Fixture fixture = seed();
        Long day2Id = travelService.addTravelDay(fixture.travelId(), new TravelDto.AddDayRequest(DAY2), fixture.owner());
        Long day2Photo = seedPhoto(fixture.owner(), day2Id, DAY2);
        Long logId = travelService.createTravelLog(day2Id, new TravelDto.LogRequest("둘째 날 일기"), fixture.owner());

        travelService.updateTravel(fixture.travelId(), update(null, List.of(fixture.day1Photo())), fixture.owner());

        assertThat(photos.existsById(day2Photo)).isFalse();
        assertThat(logs.existsById(logId)).isTrue();
    }

    @Test
    void 일차의_마지막_사진을_삭제해도_그날_일기는_남는다() {
        Fixture fixture = seed();
        Long logId = travelService.createTravelLog(fixture.day1Id(), new TravelDto.LogRequest("첫째 날 일기"), fixture.owner());
        Long day2Id = travelService.addTravelDay(fixture.travelId(), new TravelDto.AddDayRequest(DAY2), fixture.owner());
        seedPhoto(fixture.owner(), day2Id, DAY2);

        photoService.deletePhoto(fixture.day1Photo(), fixture.owner().getId());

        assertThat(photos.existsById(fixture.day1Photo())).isFalse();
        assertThat(logs.existsById(logId)).isTrue();
    }

    private TravelUpdateRequest update(String title, List<Long> photoIds) {
        TravelUpdateRequest request = new TravelUpdateRequest();
        request.setTitle(title);
        request.setPhotoIds(photoIds);
        return request;
    }

    private Fixture seed() {
        return new TransactionTemplate(transactionManager).execute(status -> {
            User owner = users.save(User.create(UUID.randomUUID() + "@example.invalid", "test-password"));
            Travel travel = travels.save(Travel.builder().user(owner).title("일기 여행")
                    .startDate(DAY1).endDate(DAY1).build());
            TravelDay day1 = days.save(TravelDay.builder().travel(travel).dayNumber(1).date(DAY1).build());
            Photo photo = photos.save(photoOn(owner, day1, DAY1));
            travel.updateRepresentativePhoto(photo.getId());
            return new Fixture(travel.getId(), owner, day1.getId(), photo.getId());
        });
    }

    private Long seedPhoto(User owner, Long dayId, LocalDate date) {
        return new TransactionTemplate(transactionManager).execute(status ->
                photos.save(photoOn(owner, days.findById(dayId).orElseThrow(), date)).getId());
    }

    private static Photo photoOn(User owner, TravelDay day, LocalDate date) {
        return Photo.builder().user(owner).travelDay(day).takenAt(LocalDateTime.of(date, java.time.LocalTime.NOON))
                .filePath("https://r2-test.invalid/" + UUID.randomUUID() + ".jpg").build();
    }

    private record Fixture(Long travelId, User owner, Long day1Id, Long day1Photo) { }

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
