package com.yeogidot.yeogidot.service.share;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeogidot.yeogidot.dto.TravelDto;
import com.yeogidot.yeogidot.entity.Photo;
import com.yeogidot.yeogidot.entity.Travel;
import com.yeogidot.yeogidot.entity.TravelDay;
import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.exception.ResourceNotFoundException;
import com.yeogidot.yeogidot.repository.CommentRepository;
import com.yeogidot.yeogidot.security.OwnershipValidator;
import com.yeogidot.yeogidot.service.GcsService;
import com.yeogidot.yeogidot.service.GeoCodingService;
import com.yeogidot.yeogidot.service.PhotoService;
import com.yeogidot.yeogidot.service.R2DeletionTaskService;
import com.yeogidot.yeogidot.service.TravelService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 공유 링크는 프론트 주소와 상관없이 토큰으로 찾는다.
 * 예전에는 프론트 주소까지 붙인 전체 URL을 저장하고 지금 주소로 다시 만든 URL과 비교해서,
 * 프론트 주소를 바꾸면(2026-02 travel.vercel.app → workers.dev) 이미 보낸 공유 링크가 열리지 않았다.
 * 저장값은 구현과 상관없이 확인하려고 share_url 컬럼을 SQL로 직접 넣고 읽는다.
 */
@SpringJUnitConfig(ShareLinkIntegrationTest.Config.class)
@TestPropertySource(properties = "app.frontend.base-url=" + ShareLinkIntegrationTest.BASE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ShareLinkIntegrationTest {
    static final String BASE = "https://new.example.test";
    static final String OLD_BASE = "https://old.example.test";

    @Autowired TravelService travels;
    @Autowired PhotoService photos;
    @Autowired CommentRepository comments;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager transactionManager;
    @PersistenceContext EntityManager entityManager;

    @Test
    void 새_공유_링크는_토큰만_저장하고_지금_프론트_주소로_돌려준다() {
        Fixture f = fixture(null);

        String url = travels.getOrCreateShareUrl(f.travelId(), f.owner());

        assertThat(url).startsWith(BASE + "/share/");
        String token = url.substring((BASE + "/share/").length());
        assertThat(token).matches("[0-9a-f-]{36}");
        assertThat(storedShareValue(f)).isEqualTo(token);
        assertThat(travels.getTravelByShareToken(token).getTravelId()).isEqualTo(f.travelId());
    }

    @Test
    void 프론트_주소를_바꾸기_전에_만든_링크도_열린다() {
        String token = newToken();
        Fixture f = fixture(OLD_BASE + "/share/" + token);

        TravelDto.DetailResponse shared = travels.getTravelByShareToken(token);

        assertThat(shared.getTravelId()).isEqualTo(f.travelId());
        assertThat(shared.getShareUrl()).isEqualTo(BASE + "/share/" + token);
    }

    @Test
    void 예전_주소의_링크로_들어온_사람도_댓글을_쓸_수_있다() {
        String token = newToken();
        Fixture f = fixture(OLD_BASE + "/share/" + token);

        Long id = photos.createComment(f.photoId(), new TravelDto.CommentCreateRequest("hello", token), f.guest());

        assertThat(comments.findById(id)).isPresent();
    }

    @Test
    void 주인이_다시_공유하면_예전_링크의_토큰을_그대로_쓴다() {
        String token = newToken();
        Fixture f = fixture(OLD_BASE + "/share/" + token);

        String url = travels.getOrCreateShareUrl(f.travelId(), f.owner());

        assertThat(url).isEqualTo(BASE + "/share/" + token);
        assertThat(storedShareValue(f)).isEqualTo(token);
        assertThat(travels.getTravelByShareToken(token).getTravelId()).isEqualTo(f.travelId());
    }

    @Test
    void 여행_상세의_공유_링크도_지금_프론트_주소로_돌려준다() {
        String token = newToken();
        Fixture f = fixture(OLD_BASE + "/share/" + token);

        TravelDto.DetailResponse detail = travels.getTravelDetail(f.travelId(), f.owner());

        assertThat(detail.getShareUrl()).isEqualTo(BASE + "/share/" + token);
    }

    @Test
    void 토큰만_남은_행도_열리고_댓글을_쓸_수_있다() {
        String token = newToken();
        Fixture f = fixture(token);

        assertThat(travels.getTravelByShareToken(token).getTravelId()).isEqualTo(f.travelId());
        Long id = photos.createComment(f.photoId(), new TravelDto.CommentCreateRequest("hello", token), f.guest());
        assertThat(comments.findById(id)).isPresent();
    }

    @Test
    void 지금_주소로_저장된_예전_형식의_링크는_그대로_열린다() {
        String token = newToken();
        Fixture f = fixture(BASE + "/share/" + token);

        assertThat(travels.getTravelByShareToken(token).getTravelId()).isEqualTo(f.travelId());
        assertThat(travels.getOrCreateShareUrl(f.travelId(), f.owner())).isEqualTo(BASE + "/share/" + token);
        Long id = photos.createComment(f.photoId(), new TravelDto.CommentCreateRequest("hello", token), f.guest());
        assertThat(comments.findById(id)).isPresent();
    }

    @Test
    void 없는_토큰이나_다른_여행의_토큰으로는_열거나_댓글을_쓸_수_없다() {
        String tokenA = newToken();
        String tokenB = newToken();
        Fixture a = fixture(OLD_BASE + "/share/" + tokenA);
        fixture(tokenB);
        long before = comments.count();

        assertThatThrownBy(() -> travels.getTravelByShareToken(newToken()))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> photos.createComment(a.photoId(),
                new TravelDto.CommentCreateRequest("hello", tokenB), a.guest()))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThat(comments.count()).isEqualTo(before);
    }

    @Test
    void 밑줄이나_퍼센트를_넣은_토큰으로_다른_여행을_열_수_없다() {
        fixture(OLD_BASE + "/share/" + newToken());

        assertThatThrownBy(() -> travels.getTravelByShareToken("________-____-____-____-____________"))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> travels.getTravelByShareToken("%"))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    private static String newToken() {
        return UUID.randomUUID().toString();
    }

    private String storedShareValue(Fixture f) {
        return new JdbcTemplate(dataSource).queryForObject(
                "SELECT share_url FROM travel WHERE travel_id = ?", String.class, f.travelId());
    }

    private Fixture fixture(String storedShareValue) {
        Fixture f = new TransactionTemplate(transactionManager).execute(status -> {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            User owner = persistUser("owner-" + suffix);
            User guest = persistUser("guest-" + suffix);
            LocalDate date = LocalDate.of(2026, 12, 1);
            Travel travel = Travel.builder().user(owner).title("share-" + suffix)
                    .startDate(date).endDate(date).build();
            entityManager.persist(travel);
            TravelDay day = TravelDay.builder().travel(travel).dayNumber(1).date(date).build();
            entityManager.persist(day);
            Photo photo = Photo.builder().user(owner).travelDay(day).filePath("https://example.test/" + suffix)
                    .takenAt(LocalDateTime.of(2026, 12, 1, 12, 0)).build();
            entityManager.persist(photo);
            return new Fixture(owner, guest, travel.getId(), photo.getId());
        });
        new JdbcTemplate(dataSource).update(
                "UPDATE travel SET share_url = ? WHERE travel_id = ?", storedShareValue, f.travelId());
        return f;
    }

    private User persistUser(String name) {
        User user = User.builder().email(name + "@example.test").password("test-only").nickname(null).build();
        entityManager.persist(user);
        return user;
    }

    private record Fixture(User owner, User guest, Long travelId, Long photoId) {}

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @EnableJpaAuditing
    @EnableJpaRepositories(basePackageClasses = CommentRepository.class)
    @Import({PhotoService.class, TravelService.class, OwnershipValidator.class})
    static class Config {
        @Bean DataSource dataSource() {
            return new DriverManagerDataSource("jdbc:h2:mem:share-" + UUID.randomUUID()
                    + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", "");
        }
        @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            var emf = new LocalContainerEntityManagerFactoryBean();
            emf.setDataSource(dataSource);
            emf.setPackagesToScan(User.class.getPackageName());
            emf.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            emf.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "create-drop"));
            return emf;
        }
        @Bean PlatformTransactionManager transactionManager(EntityManagerFactory emf) {
            return new JpaTransactionManager(emf);
        }
        @Bean GcsService gcsService() { return mock(GcsService.class); }
        @Bean GeoCodingService geoCodingService() { return mock(GeoCodingService.class); }
        @Bean R2DeletionTaskService r2DeletionTaskService() { return mock(R2DeletionTaskService.class); }
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
    }
}
