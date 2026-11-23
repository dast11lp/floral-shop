package com.floralshop.backend.payment.infra.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.floralshop.backend.RowLockHolder;
import com.floralshop.backend.TestcontainersConfiguration;
import com.floralshop.backend.ordering.application.service.OrderLockService;
import com.floralshop.backend.ordering.domain.exception.OrderLockTimeoutException;
import com.floralshop.backend.payment.application.port.out.PaymentRepositoryPort;
import com.floralshop.backend.payment.domain.exception.PaymentLockTimeoutException;

// El límite de espera de los bloqueos no queda pegado a la conexión (ADR 0016, D.4). Con UNA sola conexión en el
// grupo, todo lo que hace la prueba pasa por la misma conexión (se comprueba con pg_backend_pid). En PostgreSQL,
// Hibernate aplica el límite con "set local lock_timeout" solo durante la lectura del bloqueo y después deja el
// valor que había; si la espera se agota, la transacción se deshace y el SET LOCAL se va con ella. Así, el
// bloqueo al iniciar un pago (sin límite) sigue igual que antes.
@SpringBootTest(properties = "spring.datasource.hikari.maximum-pool-size=1")
@Import(TestcontainersConfiguration.class)
class LockTimeoutConnectionIntegrationTest {

    private static final Duration ONE_SECOND = Duration.ofSeconds(1);

    @Autowired
    OrderLockService orderLocks;

    @Autowired
    PaymentRepositoryPort payments;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transactions;

    @Autowired
    PostgreSQLContainer postgres;

    private long slotId;
    private long orderId;
    private long paymentId;

    @BeforeEach
    void setUp() {
        slotId = jdbc.queryForObject("insert into delivery_slot (slot_date, start_time, end_time, capacity, booked) "
                + "values (?, '14:00', '16:00', 4, 3) returning id", Long.class, LocalDate.of(2026, 12, 16));
        orderId = jdbc.queryForObject("insert into customer_order (public_code, status, customer_name, "
                        + "customer_email, customer_phone, delivery_address, zone_id, zone_name, shipping_fee, slot_id, "
                        + "slot_date, slot_start, slot_end, crafting_hours, slot_units, subtotal, total, "
                        + "hold_expires_at, hold_limit_at) values (?, 'PENDING_PAYMENT', 'Ana', 'ana@example.com', "
                        + "'3000000000', 'Calle 1', 1, 'Centro', 8000, ?, '2026-12-16', '14:00', '16:00', 4, 1, "
                        + "60000, 68000, '2026-12-10T15:15:00Z', '2026-12-10T15:51:00Z') returning id", Long.class,
                UUID.randomUUID(), slotId);
        jdbc.update("insert into order_line (order_id, variant_id, product_name, variant_name, unit_price, quantity, "
                + "crafting_hours, slot_units, line_total) values (?, 1, 'Ramo', 'Mediano', 60000, 1, 4, 1, 60000)",
                orderId);
        paymentId = jdbc.queryForObject("insert into payment (order_id, provider, method, status, amount) "
                + "values (-81, 'mercadopago', 'CARD', 'PENDING', 68000) returning id", Long.class);
    }

    @AfterEach
    void clean() {
        jdbc.update("delete from payment where order_id < 0");
        jdbc.update("delete from order_line where order_id = ?", orderId);
        jdbc.update("delete from customer_order where id = ?", orderId);
        jdbc.update("delete from delivery_slot where id = ?", slotId);
    }

    private String lockTimeout() {
        return jdbc.queryForObject("show lock_timeout", String.class);
    }

    private int backendPid() {
        return jdbc.queryForObject("select pg_backend_pid()", Integer.class);
    }

    @Test
    void afterTheOrderLockTimesOutTheSameConnectionHasNoLimit() throws Exception {
        int pid = backendPid();
        try (RowLockHolder other = RowLockHolder.hold(postgres, "customer_order", orderId, Duration.ofSeconds(3))) {
            assertThatThrownBy(() -> transactions.execute(tx -> orderLocks.lockById(orderId, ONE_SECOND)))
                    .isInstanceOf(OrderLockTimeoutException.class);
        }

        assertThat(backendPid()).isEqualTo(pid);
        assertThat(lockTimeout()).isEqualTo("0");
    }

    // Con el bloqueo conseguido, el límite ya no vale para el resto de la transacción, ni después.
    @Test
    void afterTheOrderLockIsTakenTheLimitIsGoneInsideAndAfterTheTransaction() {
        int pid = backendPid();

        String inside = transactions.execute(tx -> {
            orderLocks.lockById(orderId, ONE_SECOND);
            return lockTimeout();
        });

        assertThat(inside).isEqualTo("0");
        assertThat(backendPid()).isEqualTo(pid);
        assertThat(lockTimeout()).isEqualTo("0");
    }

    @Test
    void afterThePaymentLockTimesOutTheSameConnectionHasNoLimit() throws Exception {
        int pid = backendPid();
        try (RowLockHolder other = RowLockHolder.hold(postgres, "payment", paymentId, Duration.ofSeconds(3))) {
            assertThatThrownBy(() -> transactions.execute(tx -> payments.findByIdForUpdate(paymentId, ONE_SECOND)))
                    .isInstanceOf(PaymentLockTimeoutException.class);
        }

        assertThat(backendPid()).isEqualTo(pid);
        assertThat(lockTimeout()).isEqualTo("0");
    }

    @Test
    void afterThePaymentLockIsTakenTheLimitIsGoneInsideAndAfterTheTransaction() {
        int pid = backendPid();

        String inside = transactions.execute(tx -> {
            payments.findByIdForUpdate(paymentId, ONE_SECOND).orElseThrow();
            return lockTimeout();
        });

        assertThat(inside).isEqualTo("0");
        assertThat(backendPid()).isEqualTo(pid);
        assertThat(lockTimeout()).isEqualTo("0");
    }

    // La espera por una conexión libre es de 3 s para toda la aplicación (D.4): con la única conexión del grupo
    // ocupada, otra transacción se rinde hacia los 3 s, no a los 30 s que Hikari usa por defecto.
    @Test
    void withTheOnlyConnectionBusyAnotherTransactionGivesUpAtAboutThreeSeconds() throws Exception {
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = pool.submit(() -> transactions.executeWithoutResult(tx -> {
                jdbc.queryForObject("select 1", Integer.class);
                busy.countDown();
                awaitQuietly(release);
            }));
            assertThat(busy.await(10, TimeUnit.SECONDS)).isTrue();
            long start = System.nanoTime();

            assertThatThrownBy(() -> transactions.execute(tx -> jdbc.queryForObject("select 1", Integer.class)))
                    .hasRootCauseInstanceOf(SQLTransientConnectionException.class);

            Duration waited = Duration.ofNanos(System.nanoTime() - start);
            assertThat(waited).isBetween(Duration.ofMillis(2500), Duration.ofMillis(4500));
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
