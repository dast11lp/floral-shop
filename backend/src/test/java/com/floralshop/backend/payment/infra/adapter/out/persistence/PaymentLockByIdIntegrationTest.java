package com.floralshop.backend.payment.infra.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.floralshop.backend.RowLockHolder;
import com.floralshop.backend.TestcontainersConfiguration;
import com.floralshop.backend.payment.application.port.out.PaymentRepositoryPort;
import com.floralshop.backend.payment.domain.exception.PaymentLockTimeoutException;
import com.floralshop.backend.payment.domain.model.Payment;
import com.floralshop.backend.payment.domain.model.PaymentStatus;

// El candado del pago por id, con espera máxima (ADR 0016, D.4 y D.7), probado aparte del del pedido, contra
// PostgreSQL real. "Otro proceso" retiene el pago desde una conexión propia (RowLockHolder). Los pagos se preparan
// con un order_id negativo: no hay clave foránea hacia los pedidos (ADR 0013, punto 2).
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class PaymentLockByIdIntegrationTest {

    private static final Duration FIVE_SECONDS = Duration.ofSeconds(5);

    @Autowired
    PaymentRepositoryPort payments;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transactions;

    @PersistenceContext
    EntityManager em;

    @Autowired
    PostgreSQLContainer postgres;

    private long paymentId;

    @BeforeEach
    void setUp() {
        paymentId = jdbc.queryForObject("insert into payment (order_id, provider, method, status, amount, "
                + "provider_reference) values (-71, 'mercadopago', 'CARD', 'PENDING', 68000, 'ORD-LOCK-TEST') "
                + "returning id", Long.class);
    }

    @AfterEach
    void clean() {
        jdbc.update("delete from payment where order_id < 0");
    }

    private String status() {
        return jdbc.queryForObject("select status from payment where id = ?", String.class, paymentId);
    }

    // D.4: la espera se corta hacia los 5 s, sin esperar a que el otro suelte (lo retiene 7 s). La transacción se
    // deshace entera: un cambio hecho antes en la misma transacción tampoco queda.
    @Test
    void waitingLongerThanTheLimitFailsAtAboutFiveSecondsAndUndoesTheTransaction() throws Exception {
        long other = jdbc.queryForObject("insert into payment (order_id, provider, method, status, amount) "
                + "values (-72, 'mercadopago', 'CARD', 'PENDING', 68000) returning id", Long.class);
        try (RowLockHolder holder = RowLockHolder.hold(postgres, "payment", paymentId, Duration.ofSeconds(7))) {
            long start = System.nanoTime();

            assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> {
                jdbc.update("update payment set status = 'EXPIRED' where id = ?", other);
                payments.findByIdForUpdate(paymentId, FIVE_SECONDS);
            })).isInstanceOf(PaymentLockTimeoutException.class)
                    .hasMessageContainingAll(String.valueOf(paymentId), "5000 ms");

            Duration waited = Duration.ofNanos(System.nanoTime() - start);
            assertThat(waited).isBetween(Duration.ofMillis(4500), Duration.ofMillis(6500));
        }
        assertThat(jdbc.queryForObject("select status from payment where id = ?", String.class, other))
                .isEqualTo("PENDING");
        assertThat(status()).isEqualTo("PENDING");
    }

    // Si el otro suelta antes del límite, se espera y se consigue el pago.
    @Test
    void ifTheOtherReleasesInTimeItWaitsAndGetsThePayment() throws Exception {
        Payment payment;
        long start;
        try (RowLockHolder holder = RowLockHolder.hold(postgres, "payment", paymentId, Duration.ofSeconds(2))) {
            start = System.nanoTime();
            payment = transactions.execute(tx -> payments.findByIdForUpdate(paymentId, FIVE_SECONDS).orElseThrow());
        }

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThan(Duration.ofMillis(1500));
        assertThat(payment.id()).isEqualTo(paymentId);
        assertThat(payment.status()).isEqualTo(PaymentStatus.PENDING);
        assertThat(payment.providerReference()).isEqualTo("ORD-LOCK-TEST");
    }

    @Test
    void anUnknownIdIsEmpty() {
        Optional<Payment> found = transactions.execute(tx -> payments.findByIdForUpdate(-1, FIVE_SECONDS));

        assertThat(found).isEmpty();
    }

    // Un candado que se suelta al instante no protege nada.
    @Test
    void withoutATransactionItFails() {
        assertThatThrownBy(() -> payments.findByIdForUpdate(paymentId, FIVE_SECONDS))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    // "Cuidado con Hibernate" (ADR 0016, F), reforzado el 2026-11-22: aunque el pago ya se haya leído antes en la
    // misma transacción, y otro proceso lo cambie después, el bloqueo devuelve el estado actual de la base y no la
    // copia vieja que Hibernate tenía en memoria.
    @Test
    void itReturnsTheCurrentStateEvenIfThePaymentWasReadBeforeInTheTransaction() {
        Payment payment = transactions.execute(tx -> {
            assertThat(em.find(PaymentJpaEntity.class, paymentId)).isNotNull();
            changeFromAnotherConnection("update payment set status = 'EXPIRED' where id = ?", paymentId);
            return payments.findByIdForUpdate(paymentId, FIVE_SECONDS).orElseThrow();
        });

        assertThat(payment.status()).isEqualTo(PaymentStatus.EXPIRED);
    }

    // Si el pago ya se había leído antes en la misma transacción, Hibernate envuelve el tiempo agotado con una capa
    // más (comprobado el 2026-11-22). Aun así tiene que salir PaymentLockTimeoutException, y no una excepción de
    // Spring que la aplicación no puede ver. Con 2 s de espera, para no alargar la suite.
    @Test
    void aTimeoutIsRecognizedEvenIfThePaymentWasReadBeforeInTheTransaction() throws Exception {
        try (RowLockHolder holder = RowLockHolder.hold(postgres, "payment", paymentId, Duration.ofSeconds(4))) {
            long start = System.nanoTime();

            assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> {
                assertThat(em.find(PaymentJpaEntity.class, paymentId)).isNotNull();
                payments.findByIdForUpdate(paymentId, Duration.ofSeconds(2));
            })).isInstanceOf(PaymentLockTimeoutException.class)
                    .hasMessageContainingAll(String.valueOf(paymentId), "2000 ms");

            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .isBetween(Duration.ofMillis(1500), Duration.ofMillis(3500));
        }
    }

    // Un cambio hecho y guardado por "otro proceso", con su propia conexión.
    private void changeFromAnotherConnection(String sql, long id) {
        try (Connection connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()); PreparedStatement update = connection.prepareStatement(sql)) {
            update.setLong(1, id);
            update.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    // Un interbloqueo no es un tiempo agotado: PostgreSQL lo detecta en 1 s (40P01) y sale tal cual, sin disfrazarse
    // de PaymentLockTimeoutException. Dos transacciones toman dos pagos en orden contrario.
    @Test
    void aDeadlockIsNotReportedAsATimeout() throws Exception {
        long second = jdbc.queryForObject("insert into payment (order_id, provider, method, status, amount) "
                + "values (-73, 'mercadopago', 'CARD', 'PENDING', 68000) returning id", Long.class);
        CountDownLatch firstTaken = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            long start = System.nanoTime();
            Future<?> one = pool.submit(() -> transactions.executeWithoutResult(tx -> {
                payments.findByIdForUpdate(paymentId, FIVE_SECONDS);
                await(firstTaken);
                payments.findByIdForUpdate(second, FIVE_SECONDS);
            }));
            Future<?> two = pool.submit(() -> transactions.executeWithoutResult(tx -> {
                payments.findByIdForUpdate(second, FIVE_SECONDS);
                await(firstTaken);
                payments.findByIdForUpdate(paymentId, FIVE_SECONDS);
            }));

            List<Throwable> failures = new ArrayList<>();
            for (Future<?> result : List.of(one, two)) {
                try {
                    result.get(20, TimeUnit.SECONDS);
                } catch (ExecutionException ex) {
                    failures.add(ex.getCause());
                }
            }

            assertThat(failures).hasSize(1);
            assertThat(failures.get(0)).isNotInstanceOf(PaymentLockTimeoutException.class);
            assertThat(sqlState(failures.get(0))).isEqualTo("40P01");
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(4500));
        } finally {
            pool.shutdownNow();
        }
    }

    // En JPA, 0 es "no esperar" y -1 "esperar sin límite", y la pista es un entero de milisegundos: se acepta de
    // 1 ms hasta el entero más grande.
    @Test
    void theWaitMustBeBetweenOneMillisecondAndTheLargestInteger() {
        Duration tooLong = Duration.ofMillis(Integer.MAX_VALUE + 1L);
        for (Duration invalid : new Duration[] {Duration.ZERO, Duration.ofNanos(500_000), Duration.ofMillis(-1),
                tooLong}) {
            assertThatThrownBy(() -> transactions.execute(tx -> payments.findByIdForUpdate(paymentId, invalid)))
                    .hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasRootCauseMessage("La espera máxima debe estar entre 1 ms y " + Integer.MAX_VALUE
                            + " ms; vale " + invalid);
        }
        for (Duration valid : new Duration[] {Duration.ofMillis(1), Duration.ofMillis(Integer.MAX_VALUE)}) {
            Optional<Payment> found = transactions.execute(tx -> payments.findByIdForUpdate(paymentId, valid));
            assertThat(found).map(Payment::id).contains(paymentId);
        }
    }

    private static String sqlState(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    private static void await(CountDownLatch latch) {
        latch.countDown();
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("La otra transacción no tomó su primer pago a tiempo");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
