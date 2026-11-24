package com.floralshop.backend.payment.infra.adapter.in.web;

// Comprueba la firma de los avisos de UNA pasarela y dice de qué cobro son (ADR 0016, D.4, paso 1; decisión 1 del
// paso 4, opción C2, 2026-11-24).
// - La recepción del aviso es común a todas las pasarelas: busca el verificador por el nombre de la ruta
//   (/payment-notifications/{pasarela}), y solo si la firma pasa llama al procesamiento con "pasarela + referencia".
// - Cada pasarela firma distinto, así que cada una tiene el suyo, en su propio paquete de entrada
//   (in/mercadopago). Vive en infra y no en el puerto PaymentGateway: comprobar quién llama es trabajo de la puerta de
//   entrada, y así la capa de aplicación nunca ve encabezados ni parámetros HTTP (se descartó el parseWebhook del
//   ADR 0003).
// - Nunca lanza por culpa del aviso: todo lo que trae el aviso se responde con un resultado.
public interface NotificationVerifier {

    // El nombre de la pasarela, el mismo de sus pagos y de su ruta ("mercadopago").
    String provider();

    NotificationVerification verify(IncomingNotification notification);
}
