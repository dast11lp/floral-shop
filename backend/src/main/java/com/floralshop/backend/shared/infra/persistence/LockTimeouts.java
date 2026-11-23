package com.floralshop.backend.shared.infra.persistence;

import java.time.Duration;
import java.util.Objects;

import org.hibernate.exception.LockTimeoutException;

// Helper: lo común de los bloqueos con espera máxima (ADR 0016, D.4), escrito UNA sola vez para los adaptadores de
// persistencia que los usan (el del pedido y el del pago). Está en shared porque lo usan dos módulos; la regla 4 de
// ArchitectureTest lo permite solo para shared (ADR 0010).
// No lanza las excepciones de cada módulo: cada adaptador lanza la suya (OrderLockTimeoutException,
// PaymentLockTimeoutException).
public final class LockTimeouts {

    // La pista estándar de JPA para la espera máxima de un bloqueo, en milisegundos.
    public static final String HINT = "jakarta.persistence.lock.timeout";

    // Tope de vueltas al recorrer las causas: una cadena con un ciclo no deja el recorrido dando vueltas.
    private static final int MAX_CAUSES = 20;

    private LockTimeouts() {
        // clase de utilidad: no se instancia
    }

    // La espera en milisegundos para la pista. En JPA, 0 significa "no esperar nada" (NOWAIT) y -1, "esperar sin
    // límite": solo se acepta de 1 ms hasta el entero más grande. Se compara como Duration, sin pasar antes a
    // milisegundos: un valor enorme no desborda la cuenta.
    public static int toMillis(Duration maxWait) {
        Objects.requireNonNull(maxWait, "La espera máxima es obligatoria");
        if (maxWait.compareTo(Duration.ofMillis(1)) < 0
                || maxWait.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException("La espera máxima debe estar entre 1 ms y " + Integer.MAX_VALUE
                    + " ms; vale " + maxWait);
        }
        return (int) maxWait.toMillis();
    }

    // true si el error es un tiempo agotado del bloqueo. Hibernate lo envuelve de formas distintas (comprobado el
    // 2026-11-22 con PostgreSQL real):
    //   - si la fila no se había leído antes en la transacción: PessimisticLockException → LockTimeoutException;
    //   - si ya se había leído: PessimisticLockException → PessimisticEntityLockException → LockTimeoutException.
    // Por eso se busca en TODA la cadena de causas, no solo en la primera. Hibernate convierte el 55P03 de
    // PostgreSQL en LockTimeoutException; un interbloqueo (40P01) llega como LockAcquisitionException, la clase madre,
    // así que no cuenta como tiempo agotado.
    public static boolean isLockTimeout(Throwable error) {
        Throwable current = error;
        for (int i = 0; current != null && i < MAX_CAUSES; i++) {
            if (current instanceof LockTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
