package com.floralshop.backend.shared.infra.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.time.Duration;

import jakarta.persistence.PessimisticLockException;

import org.hibernate.dialect.lock.PessimisticEntityLockException;
import org.hibernate.exception.LockAcquisitionException;
import org.hibernate.exception.LockTimeoutException;
import org.junit.jupiter.api.Test;

// Lo común de los bloqueos con espera máxima (ADR 0016, D.4). Las cadenas de errores imitan las que Hibernate 7.4.5
// lanzó de verdad con PostgreSQL (comprobado el 2026-11-22). Las pruebas con la base real están en
// OrderLockByIdIntegrationTest y PaymentLockByIdIntegrationTest.
class LockTimeoutsTest {

    private static LockTimeoutException timeout() {
        return new LockTimeoutException("lock timeout", new SQLException("canceling statement", "55P03"));
    }

    // La fila no se había leído antes: la causa directa es el tiempo agotado.
    @Test
    void aTimeoutAsTheDirectCauseIsRecognized() {
        assertThat(LockTimeouts.isLockTimeout(new PessimisticLockException("lock", timeout()))).isTrue();
    }

    // La fila ya se había leído antes: entre los dos hay una capa más. Es el caso que antes se escapaba.
    @Test
    void aTimeoutBehindAnotherLayerIsRecognized() {
        PessimisticEntityLockException middle = new PessimisticEntityLockException(new Object(), "lock", timeout());

        assertThat(LockTimeouts.isLockTimeout(new PessimisticLockException("lock", middle))).isTrue();
    }

    // Un interbloqueo llega como la clase madre del tiempo agotado: no cuenta.
    @Test
    void aDeadlockIsNotATimeout() {
        LockAcquisitionException deadlock = new LockAcquisitionException("deadlock",
                new SQLException("deadlock detected", "40P01"));

        assertThat(LockTimeouts.isLockTimeout(new PessimisticLockException("lock", deadlock))).isFalse();
        assertThat(LockTimeouts.isLockTimeout(new PessimisticLockException("lock",
                new PessimisticEntityLockException(new Object(), "lock", deadlock)))).isFalse();
    }

    @Test
    void otherErrorsAreNotATimeout() {
        assertThat(LockTimeouts.isLockTimeout(null)).isFalse();
        assertThat(LockTimeouts.isLockTimeout(new IllegalStateException("otro"))).isFalse();
    }

    // Una cadena con un ciclo no deja el recorrido dando vueltas.
    @Test
    void aCycleInTheCausesEnds() {
        RuntimeException first = new RuntimeException("a");
        RuntimeException second = new RuntimeException("b", first);
        first.initCause(second);

        assertThat(LockTimeouts.isLockTimeout(first)).isFalse();
    }

    // En JPA, 0 es "no esperar" y -1 "esperar sin límite", y la pista es un entero de milisegundos.
    @Test
    void theWaitGoesFromOneMillisecondToTheLargestInteger() {
        assertThat(LockTimeouts.toMillis(Duration.ofMillis(1))).isEqualTo(1);
        assertThat(LockTimeouts.toMillis(Duration.ofSeconds(5))).isEqualTo(5000);
        assertThat(LockTimeouts.toMillis(Duration.ofMillis(Integer.MAX_VALUE))).isEqualTo(Integer.MAX_VALUE);

        for (Duration invalid : new Duration[] {Duration.ZERO, Duration.ofNanos(500_000), Duration.ofMillis(-1),
                Duration.ofMillis(Integer.MAX_VALUE + 1L), Duration.ofSeconds(Long.MAX_VALUE)}) {
            assertThatThrownBy(() -> LockTimeouts.toMillis(invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("La espera máxima debe estar entre 1 ms y " + Integer.MAX_VALUE + " ms; vale "
                            + invalid);
        }
        assertThatThrownBy(() -> LockTimeouts.toMillis(null)).isInstanceOf(NullPointerException.class);
    }
}
