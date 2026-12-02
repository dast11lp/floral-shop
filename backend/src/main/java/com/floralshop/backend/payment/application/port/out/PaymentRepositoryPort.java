package com.floralshop.backend.payment.application.port.out;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import com.floralshop.backend.payment.domain.model.Payment;
import com.floralshop.backend.payment.domain.model.PaymentStatus;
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

    // El pago de una pasarela por la referencia de su cobro, sin candado (ADR 0016, D.4, paso 2). A lo sumo hay uno:
    // la pareja pasarela y referencia es única en la tabla. No exige una transacción: la usa el coordinador antes de
    // consultar a la pasarela, fuera de toda transacción (D.6).
    Optional<Payment> findByProviderReference(String provider, String providerReference);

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

    // Los cambios del pago con lo que informó la pasarela (ADR 0016, D.4, tabla de decisión), cada uno con una
    // actualización condicional (D.8): solo cambian si el pago sigue en el estado esperado, y si no, devuelven false
    // sin tocar nada. Todos guardan el estado y el detalle del proveedor (D.1).
    // Cada uno acepta solo el resultado que le corresponde. Un resultado UNRECOGNIZED, o uno que no corresponde, es un
    // error de programación: falla antes de tocar la base, y nunca se guarda (D.4). El error es un
    // IllegalArgumentException, pero a quien llama le llega envuelto por Spring (InvalidDataAccessApiUsageException), y
    // la transacción queda marcada para deshacerse.
    // Exigen una transacción abierta (si no, fallan). Además, el pedido y el pago tienen que estar ya bloqueados, en ese
    // orden (D.7): eso no lo comprueban; es obligación de quien llama (la transacción del aviso, tanda 4).

    // A PAID, solo si el pago sigue en `expected` y tiene referencia: PENDING, o un intento cerrado (EXPIRED,
    // CANCELLED o FAILED) que la pasarela aprobó después (A.21). Solo con APPROVED, con o sin la marca de A.22.
    // resolvedAt es la hora en que se procesa la aprobación (la pasarela no la informa), también en A.21: reemplaza
    // la del cierre (decisiones del 2026-11-22).
    boolean markPaidIf(long paymentId, PaymentStatus expected, GatewayStatus status, Instant resolvedAt);

    // PENDING → EXPIRED o CANCELLED, según el resultado (EXPIRED o CANCELLED): quien llama no elige el estado.
    boolean closeIfPending(long paymentId, GatewayStatus status, Instant resolvedAt);

    // PAID → REFUNDED (A.4). Solo con REFUNDED. La hora de resolución no cambia.
    boolean markRefundedIfPaid(long paymentId, GatewayStatus status);

    // El pago sigue PENDING; solo se guarda el estado del proveedor. Solo con UNCHANGED.
    boolean recordProviderStatusIfPending(long paymentId, GatewayStatus status);
}
