package com.yeogidot.yeogidot.service.r2;

import com.yeogidot.yeogidot.entity.R2DeletionTask;
import com.yeogidot.yeogidot.repository.R2DeletionTaskRepository;
import com.yeogidot.yeogidot.service.GcsService;
import com.yeogidot.yeogidot.service.R2DeletionTaskService;
import com.yeogidot.yeogidot.service.R2DeletionWorker;
import org.junit.jupiter.api.BeforeEach;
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

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

/**
 * 업로드 실패 후 보상 삭제에 실패한 R2 파일은 DB 기록이 없어서 다른 변경과 묶을 트랜잭션이 없다.
 * 별도 트랜잭션으로 삭제 작업을 저장하고, 작업자가 일반 삭제 작업처럼 재시도하는지 확인한다.
 */
@SpringJUnitConfig(OrphanUploadDeletionIntegrationTest.Config.class)
@TestPropertySource(properties = "app.frontend.base-url=https://frontend.invalid")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OrphanUploadDeletionIntegrationTest {
    private static final String ORPHAN_URL = "https://r2-test.invalid/orphan-upload.webp";

    @Autowired private R2DeletionTaskService tasks;
    @Autowired private R2DeletionTaskRepository jobs;
    @Autowired private R2DeletionWorker worker;
    @Autowired private GcsService storage;
    @Autowired private PlatformTransactionManager transactionManager;

    @BeforeEach
    void clean() {
        jobs.deleteAll();
        reset(storage);
    }

    @Test
    void 트랜잭션_밖에서_등록한_고아_파일을_작업자가_삭제한다() {
        List<Long> ids = tasks.enqueueOrphans(List.of(ORPHAN_URL));

        assertThat(jobs.findAllById(ids)).singleElement()
                .extracting(R2DeletionTask::getStatus).isEqualTo(R2DeletionTask.Status.PENDING);

        worker.runOnce();

        verify(storage).deleteFileStrict(ORPHAN_URL);
        assertThat(jobs.findById(ids.getFirst())).get()
                .extracting(R2DeletionTask::getStatus).isEqualTo(R2DeletionTask.Status.COMPLETED);
    }

    @Test
    void 바깥_트랜잭션이_롤백돼도_고아_파일_작업은_남는다() {
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            tasks.enqueueOrphans(List.of(ORPHAN_URL));
            throw new IllegalStateException("outer upload transaction failed");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(jobs.findAll()).extracting(R2DeletionTask::getFileUrl).containsExactly(ORPHAN_URL);
    }

    @Test
    void R2_삭제가_실패하면_작업을_남겨_다시_시도한다() {
        doThrow(new IllegalStateException("R2 unavailable")).when(storage).deleteFileStrict(ORPHAN_URL);
        Long id = tasks.enqueueOrphans(List.of(ORPHAN_URL)).getFirst();

        worker.runOnce();

        assertThat(jobs.findById(id)).get().satisfies(task -> {
            assertThat(task.getStatus()).isEqualTo(R2DeletionTask.Status.PENDING);
            assertThat(task.getAttemptCount()).isEqualTo(1);
        });
    }

    @TestConfiguration(proxyBeanMethods = false)
    @Import(R2DeletionTestConfiguration.class)
    static class Config {
        @Bean(destroyMethod = "shutdown")
        EmbeddedDatabase dataSource() {
            return new EmbeddedDatabaseBuilder().generateUniqueName(true)
                    .setType(EmbeddedDatabaseType.H2).build();
        }
    }
}
