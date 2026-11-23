package com.floralshop.backend;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.testcontainers.postgresql.PostgreSQLContainer;

// "Otro proceso" que tiene bloqueada una fila: toma SELECT ... FOR UPDATE desde una conexión propia, fuera del grupo
// de la aplicación, la retiene el tiempo pedido y la suelta deshaciendo su transacción. Así las pruebas de los
// bloqueos con espera máxima (ADR 0016, D.4) no dependen del grupo de conexiones que están probando.
public final class RowLockHolder implements AutoCloseable {

    // Solo estas tablas: el nombre va dentro del texto de la sentencia, el id va como parámetro.
    private static final Set<String> TABLES = Set.of("customer_order", "payment");

    private final Thread thread;
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    private RowLockHolder(PostgreSQLContainer postgres, String table, long id, Duration holdFor) {
        if (!TABLES.contains(table)) {
            throw new IllegalArgumentException("Tabla no prevista: " + table);
        }
        CountDownLatch locked = new CountDownLatch(1);
        thread = new Thread(() -> {
            try (Connection connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                connection.setAutoCommit(false);
                try (PreparedStatement lock = connection.prepareStatement(
                        "select id from " + table + " where id = ? for update")) {
                    lock.setLong(1, id);
                    lock.executeQuery().close();
                }
                locked.countDown();
                Thread.sleep(holdFor.toMillis());
                connection.rollback();
            } catch (Throwable ex) {
                failure.set(ex);
                locked.countDown();
            }
        }, "row-lock-holder");
        thread.start();
        try {
            if (!locked.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("No se tomó el bloqueo de " + table + " " + id + " a tiempo");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
        if (failure.get() != null) {
            throw new IllegalStateException("No se pudo tomar el bloqueo de " + table + " " + id, failure.get());
        }
    }

    // Vuelve cuando la fila ya está bloqueada.
    public static RowLockHolder hold(PostgreSQLContainer postgres, String table, long id, Duration holdFor) {
        return new RowLockHolder(postgres, table, id, holdFor);
    }

    // Espera a que suelte el bloqueo.
    @Override
    public void close() throws InterruptedException {
        thread.join(Duration.ofSeconds(30).toMillis());
        if (failure.get() != null) {
            throw new IllegalStateException("Falló quien tenía el bloqueo", failure.get());
        }
    }
}
