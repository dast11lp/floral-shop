package com.floralshop.backend.payment.application.port.out;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import com.floralshop.backend.payment.domain.model.Payment;
import com.floralshop.backend.payment.domain.model.PaymentStatusReason;

// Puerto de salida: guardar y buscar pagos.
public interface PaymentRepositoryPort {

    // Guarda un pago nuevo y devuelve la versión guardada (con id).
    Payment save(Payment payment);

    // El pago con candado (SELECT ... FOR UPDATE), esperando como máximo maxWait (de 1 ms en adelante) si otro
    // proceso lo tiene (ADR 0016, D.4 y D.7). Se toma DESPUÉS del candado del pedido: pedido → pago. Exige una
    // transacción abierta. Devuelve el estado actual de la base, aunque el pago ya se hubiera leído antes en la misma
    // transacción ("Cuidado con Hibernate", ADR 0016, F). Si la espera se agota, lanza PaymentLockTimeoutException, y la transacción de quien
    // llama tiene que deshacerse.
    Optional<Payment> findByIdForUpdate(long paymentId, Duration maxWait);

    // El pago pendiente del pedido, si lo hay. Nunca hay más de uno (índice único en la tabla).
    Optional<Payment> findPendingByOrderId(long orderId);

    // Cuántos intentos del pedido llegaron a crear el cobro en la pasarela (los que tienen referencia),
    // en cualquier estado. Es lo que cuenta para el tope de intentos (ADR 0016, A.9).
    int countAttemptsWithCheckout(long orderId);

    // Anota el cobro creado en la pasarela, solo si el pago sigue PENDING (ADR 0016, D.8).
    // Cambia únicamente la referencia, el enlace y su vencimiento (null en los medios manuales).
    // Devuelve false si otro proceso ya lo cerró: entonces no toca nada.
    boolean attachCheckoutIfPending(long paymentId, String providerReference, String checkoutUrl,
                                    Instant checkoutExpiresAt);

    // Cierra el pago como FAILED con su motivo y la hora del cierre, solo si sigue PENDING (ADR 0016, D.8).
    // Devuelve false si otro proceso ya lo cerró: entonces no toca nada.
    boolean markFailedIfPending(long paymentId, PaymentStatusReason reason, Instant resolvedAt);

    // Cierra un intento "a medio crear" (ADR 0016, D.3): FAILED, "creación sin confirmar", solo si sigue PENDING,
    // sin referencia y creado antes de createdBefore (el plazo de gracia ya pasó). Devuelve false si no cumple:
    // por ejemplo, todavía está dentro del plazo, o su enlace acaba de guardarse.
    boolean closeHalfCreatedIfOlderThan(long paymentId, Instant createdBefore, Instant resolvedAt);
}
