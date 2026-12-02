package com.floralshop.backend.ordering.infra.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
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
import com.floralshop.backend.ordering.application.service.OrderLockService;
import com.floralshop.backend.ordering.domain.exception.OrderLockTimeoutException;
import com.floralshop.backend.ordering.domain.exception.OrderNotFoundException;
import com.floralshop.backend.ordering.domain.model.Order;
import com.floralshop.backend.ordering.domain.model.OrderStatus;

// El candado del pedido por id, con espera máxima (ADR 0016, D.4 y D.7), contra PostgreSQL real. "Otro proceso"
// retiene el pedido desde una conexión propia (RowLockHolder). Que el límite no quede en la conexión lo prueba
// LockTimeoutConnectionIntegrationTest, con una sola conexión en el grupo.
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OrderLockByIdIntegrationTest {

    private static final Duration FIVE_SECONDS = Duration.ofSeconds(5);

    @Autowired
    OrderLockService locks;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transactions;

    @PersistenceContext
    EntityManager em;

    @Autowired
    PostgreSQLContainer postgres;

    private long slotId;
    private final List<Long> orderIds = new ArrayList<>();
    private long orderId;
    private UUID orderCode;

    @BeforeEach
    void setUp() {
        slotId = jdbc.queryForObject("insert into delivery_slot (slot_date, start_time, end_time, capacity, booked) "
                + "values (?, '14:00', '16:00', 4, 3) returning id", Long.class, LocalDate.of(2026, 12, 16));
        orderCode = UUID.randomUUID();
        orderId = insertOrder(orderCode);
    }

    @AfterEach
    void clean() {
        for (long id : orderIds) {
            jdbc.update("delete from order_line where order_id = ?", id);
            jdbc.update("delete from customer_order where id = ?", id);
        }
        jdbc.update("delete from delivery_slot where id = ?", slotId);
    }

    // Un pedido pendiente de pago con una línea (el dominio exige al menos una). Devuelve su id.
    private long insertOrder(UUID code) {
        long id = jdbc.queryForObject("insert into customer_order (public_code, status, customer_name, "
                        + "customer_email, customer_phone, delivery_address, zone_id, zone_name, shipping_fee, slot_id, "
                        + "slot_date, slot_start, slot_end, crafting_hours, slot_units, subtotal, total, "
                        + "hold_expires_at, hold_limit_at) values (?, 'PENDING_PAYMENT', 'Ana', 'ana@example.com', "
                        + "'3000000000', 'Calle 1', 1, 'Centro', 8000, ?, '2026-12-16', '14:00', '16:00', 4, 1, "
                        + "60000, 68000, '2026-12-10T15:15:00Z', '2026-12-10T15:51:00Z') returning id", Long.class,
                code, slotId);
        jdbc.update("insert into order_line (order_id, variant_id, product_name, variant_name, unit_price, quantity, "
                + "crafting_hours, slot_units, line_total) values (?, 1, 'Ramo', 'Mediano', 60000, 1, 4, 1, 60000)", id);
        orderIds.add(id);
        return id;
    }

    private int booked() {
        return jdbc.queryForObject("select booked from delivery_slot where id = ?", Integer.class, slotId);
    }

    // D.4: la espera se corta hacia los 5 s, sin esperar a que el otro suelte (lo retiene 7 s). La transacción se
    // deshace entera: un cambio hecho antes en la misma transacción tampoco queda.
    @Test
    void waitingLongerThanTheLimitFailsAtAboutFiveSecondsAndUndoesTheTransaction() throws Exception {
        try (RowLockHolder other = RowLockHolder.hold(postgres, "customer_order", orderId, Duration.ofSeconds(7))) {
            long start = System.nanoTime();

            assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> {
                jdbc.update("update delivery_slot set booked = booked + 1 where id = ?", slotId);
                locks.lockById(orderId, FIVE_SECONDS);
            })).isInstanceOf(OrderLockTimeoutException.class)
                    .hasMessageContainingAll(String.valueOf(orderId), "5000 ms");

            Duration waited = Duration.ofNanos(System.nanoTime() - start);
            assertThat(waited).isBetween(Duration.ofMillis(4500), Duration.ofMillis(6500));
        }
        assertThat(booked()).isEqualTo(3);
    }

    // Si el otro suelta antes del límite, se espera y se consigue el pedido. Que espere prueba que pide un bloqueo:
    // una lectura sin candado no esperaría.
    @Test
    void ifTheOtherReleasesInTimeItWaitsAndGetsTheOrder() throws Exception {
        Order order;
        long start;
        try (RowLockHolder other = RowLockHolder.hold(postgres, "customer_order", orderId, Duration.ofSeconds(2))) {
            start = System.nanoTime();
            order = transactions.execute(tx -> locks.lockById(orderId, FIVE_SECONDS));
        }

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThan(Duration.ofMillis(1500));
        assertThat(order.publicCode()).isEqualTo(orderCode);
        assertThat(order.id()).isEqualTo(orderId);
    }

    // "Cuidado con Hibernate" (ADR 0016, F), reforzado el 2026-11-22: aunque el pedido ya se haya leído antes en
    // la misma transacción, y otro proceso lo cambie después, el bloqueo devuelve el estado actual de la base y no
    // la copia vieja que Hibernate tenía en memoria.
    @Test
    void itReturnsTheCurrentStateEvenIfTheOrderWasReadBeforeInTheTransaction() {
        Order order = transactions.execute(tx -> {
            assertThat(em.find(CustomerOrderJpaEntity.class, orderId)).isNotNull();
            changeFromAnotherConnection("update customer_order set status = 'CANCELLED' where id = ?", orderId);
            return locks.lockById(orderId, FIVE_SECONDS);
        });

        assertThat(order.status()).isEqualTo(OrderStatus.CANCELLED);
    }

    // Si el pedido ya se había leído antes en la misma transacción, Hibernate envuelve el tiempo agotado con una capa
    // más (comprobado el 2026-11-22). Aun así tiene que salir OrderLockTimeoutException, y no una excepción de Spring
    // que la aplicación no puede ver. Con 2 s de espera, para no alargar la suite.
    @Test
    void aTimeoutIsRecognizedEvenIfTheOrderWasReadBeforeInTheTransaction() throws Exception {
        try (RowLockHolder other = RowLockHolder.hold(postgres, "customer_order", orderId, Duration.ofSeconds(4))) {
            long start = System.nanoTime();

            assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> {
                assertThat(em.find(CustomerOrderJpaEntity.class, orderId)).isNotNull();
                locks.lockById(orderId, Duration.ofSeconds(2));
            })).isInstanceOf(OrderLockTimeoutException.class)
                    .hasMessageContainingAll(String.valueOf(orderId), "2000 ms");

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
    // de OrderLockTimeoutException. Dos transacciones toman dos pedidos en orden contrario.
    @Test
    void aDeadlockIsNotReportedAsATimeout() throws Exception {
        long second = insertOrder(UUID.randomUUID());
        CountDownLatch firstTaken = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            long start = System.nanoTime();
            Future<?> one = pool.submit(() -> transactions.executeWithoutResult(tx -> {
                locks.lockById(orderId, FIVE_SECONDS);
                await(firstTaken);
                locks.lockById(second, FIVE_SECONDS);
            }));
            Future<?> two = pool.submit(() -> transactions.executeWithoutResult(tx -> {
                locks.lockById(second, FIVE_SECONDS);
                await(firstTaken);
                locks.lockById(orderId, FIVE_SECONDS);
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
            assertThat(failures.get(0)).isNotInstanceOf(OrderLockTimeoutException.class);
            assertThat(sqlState(failures.get(0))).isEqualTo("40P01");
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(4500));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void anUnknownIdIsNotFound() {
        assertThatThrownBy(() -> transactions.execute(tx -> locks.lockById(-1, FIVE_SECONDS)))
                .isInstanceOf(OrderNotFoundException.class)
                .hasMessageContaining("-1");
    }

    // Un candado que se suelta al instante no protege nada.
    @Test
    void withoutATransactionItFails() {
        assertThatThrownBy(() -> locks.lockById(orderId, FIVE_SECONDS))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    // En JPA, 0 es "no esperar" y -1 "esperar sin límite", y la pista es un entero de milisegundos: se acepta de
    // 1 ms hasta el entero más grande.
    @Test
    void theWaitMustBeBetweenOneMillisecondAndTheLargestInteger() {
        Duration tooLong = Duration.ofMillis(Integer.MAX_VALUE + 1L);
        for (Duration invalid : new Duration[] {Duration.ZERO, Duration.ofNanos(500_000), Duration.ofMillis(-1),
                tooLong}) {
            assertThatThrownBy(() -> transactions.execute(tx -> locks.lockById(orderId, invalid)))
                    .hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasRootCauseMessage("La espera máxima debe estar entre 1 ms y " + Integer.MAX_VALUE
                            + " ms; vale " + invalid);
        }
        assertThat(transactions.execute(tx -> locks.lockById(orderId, Duration.ofMillis(1))).id()).isEqualTo(orderId);
        assertThat(transactions.execute(tx -> locks.lockById(orderId, Duration.ofMillis(Integer.MAX_VALUE))).id())
                .isEqualTo(orderId);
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
                throw new IllegalStateException("La otra transacción no tomó su primer pedido a tiempo");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
