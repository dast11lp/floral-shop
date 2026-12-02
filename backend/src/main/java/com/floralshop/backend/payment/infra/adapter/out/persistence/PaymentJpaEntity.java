package com.floralshop.backend.payment.infra.adapter.out.persistence;

import java.math.BigDecimal;
import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

// Refleja la tabla payment, que es de payment. order_id es un dato, sin relación JPA con los pedidos
// (ADR 0013, punto 2). created_at lo pone la base de datos y aquí solo se lee (plazo de gracia, ADR 0016, D.3).
// status_reason, resolved_at, checkout_expires_at, provider_status y provider_status_detail solo los escriben las
// actualizaciones condicionales de PaymentJpaRepository (ADR 0016, D.8): un pago nuevo nace sin ellos, y la entidad
// nunca se reescribe entera.
// Un intento se guarda primero sin cobro (sin referencia ni URL) y se completa después de crearlo en la pasarela.
@Entity
@Table(name = "payment")
public class PaymentJpaEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_id", nullable = false, updatable = false)
    private Long orderId;

    @Column(nullable = false, updatable = false, length = 30)
    private String provider;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 30)
    private PaymentMethodColumn method;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentStatusColumn status;

    @Column(nullable = false, updatable = false, precision = 12, scale = 2)
    private BigDecimal amount;

    @Column(name = "provider_reference", length = 100)
    private String providerReference;

    @Column(name = "checkout_url", length = 500)
    private String checkoutUrl;

    @Enumerated(EnumType.STRING)
    @Column(name = "status_reason", length = 30)
    private PaymentStatusReasonColumn statusReason;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    @Column(name = "created_at", insertable = false, updatable = false)
    private Instant createdAt;

    // Hasta cuándo se puede pagar el cobro en la pasarela (V10). Lo escribe attachCheckoutIf.
    @Column(name = "checkout_expires_at")
    private Instant checkoutExpiresAt;

    // El último estado que informó la pasarela, guardado aparte del estado interno (V10; ADR 0016, D.1). Solo se
    // guardan resultados reconocidos, que ya cumplen el formato de GatewayStatus; uno no reconocido nunca (D.4).
    @Column(name = "provider_status", length = 50)
    private String providerStatus;

    @Column(name = "provider_status_detail", length = 50)
    private String providerStatusDetail;

    protected PaymentJpaEntity() {
    }

    PaymentJpaEntity(Long id, Long orderId, String provider, PaymentMethodColumn method, PaymentStatusColumn status,
                     BigDecimal amount, String providerReference, String checkoutUrl) {
        this.id = id;
        this.orderId = orderId;
        this.provider = provider;
        this.method = method;
        this.status = status;
        this.amount = amount;
        this.providerReference = providerReference;
        this.checkoutUrl = checkoutUrl;
    }

    public Long getId() { return id; }
    public Long getOrderId() { return orderId; }
    public String getProvider() { return provider; }
    PaymentMethodColumn getMethod() { return method; }
    PaymentStatusColumn getStatus() { return status; }
    public BigDecimal getAmount() { return amount; }
    public String getProviderReference() { return providerReference; }
    public String getCheckoutUrl() { return checkoutUrl; }
}
