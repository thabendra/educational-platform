package com.sparta.platform.core.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.platform.core.data.ExampleApplication.Example;
import com.sparta.platform.core.data.ExampleApplication.ExampleRepository;
import com.sparta.platform.core.id.Ids;

/** BaseEntity on a real PostgreSQL with db/common applied by Flyway (PLT-03 AC-2, AC-3, AC-4 data side). */
@SpringBootTest(classes = ExampleApplication.class)
class BaseEntityTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry r) {
        JpaTestSupport.register(r);
    }

    @Autowired
    ExampleRepository repository;

    @Autowired
    PlatformTransactionManager transactions;

    @Test
    void aNewEntityIsOneInsertAndNoSelect() {                                        // AC-2
        Example example = new Example(Ids.newId(), "new");
        assertThat(example.isNew()).isTrue();

        SqlLog.clear();
        Example saved = repository.save(example);

        assertThat(SqlLog.statements()).hasSize(1);
        assertThat(SqlLog.statements().getFirst()).startsWith("insert into example");
        assertThat(saved).isSameAs(example);
        assertThat(saved.isNew()).isFalse();
        assertThat(saved.getVersion()).isZero();
        assertThat(saved.getCreatedAt()).isNotNull();
        assertThat(saved.getUpdatedAt()).isEqualTo(saved.getCreatedAt());
    }

    @Test
    void aChangeRaisesVersionAndTheDatabaseSetsUpdatedAt() throws Exception {      // AC-3
        Example saved = repository.save(new Example(Ids.newId(), "before"));
        Thread.sleep(5);

        SqlLog.clear();
        Example changed = inTransaction(() -> {
            Example loaded = repository.findById(saved.getId()).orElseThrow();
            assertThat(loaded.isNew()).isFalse();
            loaded.rename("after");
            return repository.saveAndFlush(loaded);
        });

        // One SELECT to load, one UPDATE that also returns updated_at: no extra SELECT afterwards.
        assertThat(SqlLog.statements()).hasSize(2);
        assertThat(SqlLog.statements().get(0)).startsWith("select");
        assertThat(SqlLog.statements().get(1)).startsWith("update example");
        assertThat(changed.getVersion()).isEqualTo(1);
        assertThat(changed.getUpdatedAt()).isAfter(changed.getCreatedAt());
        Example stored = repository.findById(saved.getId()).orElseThrow();
        assertThat(stored.name()).isEqualTo("after");
        assertThat(stored.getVersion()).isEqualTo(1);
        assertThat(stored.getUpdatedAt()).isEqualTo(changed.getUpdatedAt());
        assertThat(stored.getCreatedAt()).isEqualTo(saved.getCreatedAt());
    }

    @Test
    void savingWithNoChangeSendsNoUpdate() {
        Example saved = repository.save(new Example(Ids.newId(), "same"));

        SqlLog.clear();
        inTransaction(() -> repository.saveAndFlush(repository.findById(saved.getId()).orElseThrow()));

        assertThat(SqlLog.statements()).noneMatch(sql -> sql.startsWith("update"));
        assertThat(repository.findById(saved.getId()).orElseThrow().getVersion()).isZero();
    }

    @Test
    void aLoadedEntitySavedAgainIsUpdatedNotInsertedTwice() {
        Example saved = repository.save(new Example(Ids.newId(), "one"));
        Example detached = repository.findById(saved.getId()).orElseThrow();
        detached.rename("two");

        repository.save(detached);

        assertThat(repository.findById(saved.getId()).orElseThrow().getVersion()).isEqualTo(1);
    }

    @Test
    void ofTwoCopiesSavedTheSecondFailsAndTheFirstChangeIsKept() {                 // AC-4 (data side)
        Example saved = repository.save(new Example(Ids.newId(), "start"));
        Example anna = repository.findById(saved.getId()).orElseThrow();
        Example ben = repository.findById(saved.getId()).orElseThrow();

        anna.rename("by anna");
        repository.save(anna);
        ben.rename("by ben");

        assertThatThrownBy(() -> repository.save(ben)).isInstanceOf(ObjectOptimisticLockingFailureException.class);
        Example stored = repository.findById(saved.getId()).orElseThrow();
        assertThat(stored.name()).isEqualTo("by anna");
        assertThat(stored.getVersion()).isEqualTo(1);
    }

    @Test
    void anEntityCannotBeMadeWithoutAnId() {
        assertThatThrownBy(() -> new Example(null, "x"))
                .isInstanceOf(NullPointerException.class).hasMessageContaining("Ids.newId()");
    }

    @Test
    void sameIdAndClassMeansEqual() {
        UUID id = Ids.newId();
        Example a = new Example(id, "a");
        Example b = new Example(id, "b");

        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
        assertThat(a).isNotEqualTo(new Example(Ids.newId(), "a"));
    }

    @Test
    void aLazyReferenceEqualsTheLoadedRow() {
        Example saved = repository.save(new Example(Ids.newId(), "proxy"));
        inTransaction(() -> {
            Example reference = repository.getReferenceById(saved.getId());       // a Hibernate proxy
            assertThat(reference).isEqualTo(saved);
            assertThat(reference.hashCode()).isEqualTo(saved.hashCode());
            return null;
        });
    }

    private <T> T inTransaction(java.util.function.Supplier<T> work) {
        return new TransactionTemplate(transactions).execute(status -> work.get());
    }
}
