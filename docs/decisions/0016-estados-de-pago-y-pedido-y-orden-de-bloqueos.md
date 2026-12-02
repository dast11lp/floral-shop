# 0016. Estados de pago y pedido, y orden de bloqueos (enmienda prevista del 0003, 0012, 0013 y 0014)

**Estado:** propuesta, borrador para revisión. Tiene secciones condicionadas por decisiones pendientes (sección G). Todavía no enmienda ningún ADR: la reconciliación con el 0003, 0012, 0013 y 0014 se hace después de aprobar este documento. · **Fecha:** 2026-11-12

## Contexto
Antes de construir el aviso de Mercado Pago (PR 2 de pagos) se revisó cómo cambian de estado un pago y un pedido. La revisión encontró:

- **Modelos incompletos.** El pedido tiene cuatro estados y ninguna regla de transición. El pago no tiene un estado para el reembolso.
- **Contradicciones entre ADR.** Sobre qué hacer cuando un pago se rechaza o vence (0012 punto 1.6, 0012 punto 9, 0014 punto 3), sobre los avisos de un pago que ya no está pendiente (0014 punto 5) y sobre cuántos intentos de pago tiene un pedido (0014 punto 3 frente a las precisiones del 0013 y del 0014).
- **Una carrera en el código del PR 1b.** Al iniciar un pago, el estado del pedido se revisa fuera de la transacción, y si la retención no se puede extender, el intento sigue igual. Un aviso que confirma el pedido al mismo tiempo podría dejar un segundo cobro para un pedido ya pagado.
- **Los estados de Mercado Pago no corresponden uno a uno con los nuestros.** La API de Orders tiene más estados que nuestro pago, y algunos no son definitivos.

### Cómo leer este documento
- **Decisión de negocio:** la aprobó el negocio. Cambiarla es otra decisión.
- **Regla de arquitectura:** cómo debe comportarse el sistema para cumplir las decisiones. Está aprobada como concepto; que el código la cumpla se comprueba al implementar.
- **Detalle de implementación:** orientativo. Puede cambiar sin tocar las decisiones ni las reglas.
- **Pendiente (Pn):** falta una definición. La parte del documento que depende de ella no es definitiva. Las alternativas se listan sin elegir. Si hay una recomendación técnica, se indica como **recomendación sin aprobar**, que no es una decisión.
- **Comprobación (Vn):** algo que solo se sabe probando en el sandbox de Mercado Pago. Cada una indica si ya tiene resultado. Las migraciones de la base de datos se escriben siempre "migración Vn", para no confundirlas con las comprobaciones.
- **Regla operativa provisional:** una regla adoptada con la evidencia disponible, sin garantía documental del proveedor. Se indica como tal y dice qué la haría revisar.

## Definiciones

**Estado interno y estado del proveedor.**
- El **estado interno** representa nuestra decisión sobre el pago: el que deciden nuestras reglas.
- El **estado del proveedor** representa lo que informó Mercado Pago.
- Son cosas distintas y no se corresponden uno a uno. Ejemplo: estado interno `PENDING` mientras Mercado Pago informa `processing / in_process`.

**Estados de una order de Mercado Pago: dos niveles.** Mercado Pago informa cada order con dos campos de niveles distintos:
- **`status`**: el estado de la order (por ejemplo, `processed`).
- **`status_detail`**: el detalle dentro de ese estado (por ejemplo, `accredited`).

Un detalle no es un estado ni está a su mismo nivel. En este documento se escriben juntos como `status / status_detail`. Así, `processed / accredited` significa estado `processed` con detalle `accredited`.

Mercado Pago publica dos páginas de estados de order que **no coinciden**: la de **Checkout Pro vía Orders** (nuestra integración) y la de **Checkout API vía Orders** (otra integración). Las garantías de una no se trasladan a la otra, y lo observado en nuestro sandbox tampoco es una garantía documental.

| `status` | Checkout Pro (página oficial, consultada el 2026-11-12) | Checkout API (solo referencia) | Visto en nuestro sandbox (Checkout Pro) |
|---|---|---|---|
| `created` | `created` | — | `created` |
| `processing` | `in_process`, `pending_review_manual` | — | `in_process` |
| `processed` | `accredited`, `partially_refunded` | — | `accredited` |
| `action_required` | `waiting_capture` | incluye `waiting_retry` | **`waiting_retry`** |
| `failed` | varios detalles de rechazo (por ejemplo, `rejected_by_issuer`, `insufficient_amount`, `max_attempts_exceeded`) | `failed`, `expired` | **`failed`, `expired`** |
| `refunded` | `refunded` | — | — |
| `canceled` | `canceled` ("cancelada o expiró") | `canceled`, `expired` | `canceled`, `expired` |

*(La columna de Checkout API es solo referencia y se vuelve a contrastar con su página cuando se use.)*

- **El motivo del rechazo está en la transacción** (`transactions.payments[].status_detail`), no en la order.
- **Una order puede tener varias transacciones.** El rechazo de una transacción no cierra la order: en el sandbox, la order quedó `action_required / waiting_retry` y una segunda transacción la aprobó en el mismo checkout (V1).

El ciclo documentado se describe con los estados, no con los detalles:
- `created → processing → processed`;
- `created → canceled`;
- `created → failed`;
- `processed → refunded`.

**No se ha confirmado si `failed` es un estado terminal en Checkout Pro vía Orders.** Es una incertidumbre documentada que no bloquea la implementación (V1). Se maneja con reglas operativas provisionales (A.18 a A.21).

**Dos vencimientos distintos.** No son el mismo evento:
1. **Vencimiento del cobro (checkout) en Mercado Pago.** El cobro se crea con `expiration_time` = `PT15M` (ADR 0014, precisión del 2026-11-12). En el sandbox, el enlace dejó de funcionar a los 15 minutos, y la API informó `canceled / expired` unos 2,5 minutos después.
2. **Vencimiento de la retención de la franja.**
   - Vive en el pedido: `hold_expires_at`, con tope en `hold_limit_at` (ADR 0013, precisión del 2026-11-12).
   - Empieza en 15 minutos.
   - Cada intento la extiende a "ahora + los minutos de su opción" (36 con tarjeta).
   - Nunca pasa del tope de 51 minutos desde la creación del pedido.

**Cómo se ve el vencimiento del cobro** (observado en el sandbox):
- si la order no tuvo transacciones, queda `canceled / expired`;
- si tuvo transacciones rechazadas (estaba en `waiting_retry`), queda **`failed / expired`**.

En los dos casos, el cambio llegó entre 2,5 y 2,7 minutos después del vencimiento (V1).

El vencimiento del cobro no cancela el pedido; lo cancela el vencimiento de la retención (A.12).

## Decisión

### A. Decisiones de negocio (aprobadas)

1. **Pago aprobado, pedido confirmado.** Si el pago se aprueba mientras el pedido está pendiente de pago, el pedido queda confirmado y conserva su franja (ADR 0012, punto 1.5).
2. **Pago en revisión cuando vence la retención (C2).** C2 aplica **exactamente a estos dos pares** de estado y detalle de Mercado Pago:
   - `processing / in_process`;
   - `processing / pending_review_manual` (incorporado el 2026-11-13, P7 caso 2).

   Si vence la retención y la consulta de estado a Mercado Pago devuelve uno de esos dos pares:
   - el pago sigue `PENDING`;
   - el pedido pasa a `PENDING_PAYMENT_NO_SLOT`;
   - se libera la franja.

   Si después Mercado Pago confirma el pago, el pedido pasa a `PAID_WITHOUT_SLOT` y la florista coordina la entrega a mano. No se cancela el pedido ni se le reasigna la franja automáticamente.

   - **Por qué esos dos:** representan pagos todavía sin resolución, que no se pueden cancelar (la cancelación solo admite `created` y `action_required`; V2) y cuya duración no controlamos. Mantener la franja indefinidamente iría contra el ADR 0013 (punto 5: los pagos en revisión no bloquean el cupo).
   - **No se generaliza** a cualquier detalle futuro de `processing`. Un detalle que no esté en esta lista no aplica C2: se trata como un resultado no reconocido, y la franja no se libera (A.13). Incorporarlo a C2 sería una decisión nueva.
   - Qué pasa con los demás estados del proveedor al vencer la retención está en A.13, A.14 y A.15.
   - **Efectos parecidos por otras causas (2026-11-14).** A.19 y A.20 también liberan la franja y dejan el pedido `PENDING_PAYMENT_NO_SLOT` con el pago `PENDING`, en otros casos. Son decisiones aparte, con su propio motivo y sus propios mensajes (A.23). **No amplían la lista de C2 ni usan su mensaje de "en revisión".**
3. **Pago aprobado sin franja.** Una aprobación que llega cuando la franja ya se liberó deja el pedido en `PAID_WITHOUT_SLOT` (ADR 0012, punto 10). No se reasigna la franja: la florista gestiona el caso.
4. **Reembolso (F1).** Cuando un pago pasa de `PAID` a `REFUNDED`, el flujo del reembolso no cambia el estado del pedido. Se avisa a la florista para que gestione el caso. El mecanismo del aviso está pendiente (P11).
5. **Visibilidad del pago en revisión (D5).**
   - El cliente y la florista pueden ver que el pago está en revisión, con mensajes apropiados para cada uno.
   - Si se aplicó C2, el mensaje al cliente aclara que la franja se liberó y que, si el pago se aprueba, la florista coordinará la entrega.
   - El mensaje de "en revisión" solo se usa cuando se aplicó C2. Los demás casos tienen su mensaje en A.23.
6. **`CANCELLED` es un estado final del pedido.**
7. **Compras duplicadas.** Si dos pedidos independientes terminan pagados por una misma compra repetida, la florista lo gestiona a mano. No hay detección ni bloqueo automático.
8. **Varios intentos de pago por pedido (D1-A, aprobada el 2026-11-13).**
   - Un carrito origina un pedido (`Order`). Un pedido puede tener varios pagos (`Payment`), uno por cada intento.
   - Cada intento tiene su propio ciclo de vida y su propia referencia en Mercado Pago.
   - Un intento que termina en `FAILED`, `EXPIRED` o `CANCELLED` se conserva como historial y no se reutiliza: no se le asocia otro cobro ni vuelve a `PENDING`.
     - **Única excepción (A.21, 2026-11-14):** si Mercado Pago confirma después una aprobación de ese intento, pasa a `PAID`, porque el dinero llegó.
   - **Un intento termina cuando la pasarela cierra la unidad de cobro de ese intento** (en Mercado Pago, la order), **no cuando se rechaza una transacción** (2026-11-14). Qué cuenta como cierre lo decide el adaptador de cada pasarela (A.17, A.18).
   - **Los reintentos que ofrece el propio checkout** (por ejemplo, otra tarjeta dentro de la misma order; el checkout solo muestra el medio elegido, así que pasar a otro medio es un cambio de opción, P13) **pertenecen al mismo intento** (2026-11-14). No crean un pago nuevo, no cuentan para el tope de A.9 y no extienden la retención (A.11). Mientras la retención siga vigente, el cliente vuelve a ese mismo checkout con el enlace guardado (A.23). Visto en Mercado Pago (V1); para Wompi, P19.
   - Mientras el pedido siga elegible para pagar, se puede crear otro intento asociado al mismo pedido, sin crear un pedido nuevo. El carrito sigue en el `localStorage` del navegador.
   - Nunca hay dos pagos `PENDING` a la vez para un mismo pedido.
   - Cambiar de opción de pago puede implicar cancelar el intento anterior y crear otro, también sin crear un pedido nuevo. Llega en el PR 2b, con el cierre del cobro anterior verificado antes de crear el nuevo (P13).
9. **Límite de intentos (aprobado el 2026-11-13).**
   - **No se crea un intento nuevo si la retención del pedido ya venció.** El tiempo es el límite principal.
   - Tampoco si el pedido está `PENDING_PAYMENT` con la marca `no_slot_since` anotada: es un dato inconsistente (D.10). Se responde igual que a un pedido que no se puede pagar, y queda un error operativo (F, "El pedido ante un pago resuelto"; 2026-11-22).
   - **Máximo 5 intentos por pedido.**
     - Solo cuentan los intentos que llegaron a crear el cobro en Mercado Pago (los que tienen referencia). Un intento que falló antes de crear el cobro no cuenta.
     - El tope solo se revisa al crear un intento nuevo, nunca mientras hay uno pendiente. Un intento cuya creación no se confirmó (`FAILED` sin referencia, D.3) no consume el tope. Un intento cerrado por cambiar de opción sí lo consume (P13).
     - El valor 5 es de arranque, sin datos que lo respalden. Se guarda como ajuste en la base de datos (igual que los 15 y 51 minutos), para cambiarlo sin tocar el código, y se ajusta con datos reales.
   - El límite es **por pedido, no por cliente**. Si un pedido agota sus intentos, el cliente puede crear un pedido nuevo con su carrito.
10. **La franja tras un intento sin pago (P2, aprobada el 2026-11-13).**
    - Si un intento falla, vence o se cancela, la franja **sigue reservada** hasta que venza la retención del pedido.
    - El fallo o la cancelación de un intento **no acorta ni reinicia** la retención, y no libera la franja.
    - Los intentos siguientes usan la misma retención del pedido, que nunca pasa del tope de 51 minutos desde su creación.
11. **Extensión de la retención en cada intento (aprobada el 2026-11-13).**
    - Al crear un intento nuevo, el vencimiento de la retención pasa a ser:

      **nuevo vencimiento = el menor entre (tope) y (el mayor entre el vencimiento actual y "ahora + minutos de la opción")**

      donde el tope es la creación del pedido + 51 minutos (`hold_limit_at`).
    - En palabras: se extiende hasta "ahora + los minutos de la opción" si eso es más tarde que el vencimiento actual. Nunca se acorta y nunca pasa del tope.
    - Ejemplo: el vencimiento actual es 10:36 y un intento con una opción de menos minutos calcularía 10:20. El vencimiento se queda en 10:36.
    - La regla es genérica: los minutos son los de cada combinación de pasarela y medio (`payment_method_policy`), no solo los 36 de la tarjeta de Mercado Pago.
    - Es la regla del ADR 0013 (precisión del 2026-11-12), y coincide con el código actual (`OrderHoldService.extendHold`; la base vuelve a comprobar el tope en `updateHold`).
    - No puede revivir una retención vencida, porque con la retención vencida no se crean intentos (A.9). Tampoco ocurre mientras un pago está en revisión, porque ese pago está `PENDING` y no se puede crear otro intento (A.8).
    - **No elimina un caso, resuelto en A.13:** un intento iniciado cerca del tope tiene la retención cortada en el minuto 51, pero su cobro puede seguir abierto en Mercado Pago hasta 15 minutos después de crearse.
12. **El vencimiento del cobro no cancela el pedido (P3, aprobada el 2026-11-13).**
    - Cuando vence el cobro en Mercado Pago (15 minutos), ese intento queda `EXPIRED` (Mercado Pago lo informa como `canceled / expired`, o como `failed / expired` según A.18) y el pedido sigue `PENDING_PAYMENT`, con su franja, hasta que vence la retención (A.10).
    - Mientras la retención siga vigente y no se haya llegado al tope de intentos, el cliente puede crear otro intento (A.8 y A.9).
    - Se acepta que esto permite el caso de A.21 y A.22: una aprobación tardía del intento anterior mientras hay otro abierto.
    - **Lo que cancela un pedido sin pagar es el vencimiento de la retención, no el del cobro.** Al vencer la retención, el job toma el bloqueo del pedido, vuelve a comprobar su estado y `hold_expires_at` (D.9) y, si no hay pago aprobado ni pendiente, lo cancela y libera la franja.
    - Qué hace el job si al vencer la retención todavía hay un pago pendiente está en A.13 (cobro abierto) y en A.2 (C2, `processing / in_process` y `processing / pending_review_manual`); `action_required / waiting_capture` en A.14, y la falta de respuesta en A.15.
13. **El job al vencer la retención con el cobro abierto (P7, caso 1, aprobado el 2026-11-13).**
    - **Qué pedidos busca el job:** todo pedido `PENDING_PAYMENT` con `hold_expires_at` vencido, **tenga o no pagos y sean del estado que sean**. Esta lectura solo encuentra candidatos; no decide nada.
    - **Procesa cada pedido de corrido**, en tres fases:
      1. **Fase 1, sin transacción ni bloqueos:**
         - Si el pedido tiene un pago `PENDING`, consulta su estado a Mercado Pago. Si ese pago no tiene referencia, no consulta nada: se aplica la fila del intento a medio crear (D.3).
         - Si está `created`, pide cancelarlo con una **llave de idempotencia nueva en cada llamada** (`X-Idempotency-Key`, obligatoria en ese endpoint). La llave empieza con el código del pedido y el id del pago, para poder rastrearla: `cancel-{código del pedido}-{id del pago}-{UUID nuevo}`. Cada cancelación, salga bien o mal, deja una línea en el log. *(Cambiado el 2026-11-22: antes era la misma llave para ese pago; el porqué está en H, comprobaciones del 2026-11-22.)*
         - Si la cancelación no responde un 200 con `canceled` (un error, un 409, un tiempo agotado o una respuesta ambigua), no supone nada: **vuelve a consultar el estado real**, y vale lo que diga esa consulta.
         - Si el pedido tiene un pago `PAID`, consulta también ese cobro (ver la fila de reparación).
      2. **Fase 2, en una transacción corta:**
         - Bloquea el pedido y vuelve a comprobar su estado y `hold_expires_at` (D.9).
         - Bloquea el pago, con la primera lectura del pago en esa transacción. *(Desde el 2026-11-22, el bloqueo vuelve a leer la fila después de tomarla, así que no depende de este orden; ver "Cuidado con Hibernate", en F.)*
         - Aplica la tabla de abajo.
      3. **Nunca se llama a Mercado Pago con el pedido bloqueado** (D.6).
    - **La ventana entre la fase 1 y la fase 2 se busca mínima, pero no tiene una duración garantizada.** Incluye la espera por una conexión de la base y por el bloqueo del pedido (por ejemplo, si un aviso lo tiene tomado). No se hace una segunda consulta antes de la fase 2: la ventana sería prácticamente igual, y costaría otra llamada y otro posible resultado desconocido. Si Mercado Pago cambia el estado en esa ventana (por ejemplo, aprueba un pago que vimos `in_process`), el desfase queda cubierto por `PAID_WITHOUT_SLOT` y por la siguiente pasada. Se acepta ese desfase.

    **Tabla de decisión de la fase 2** (con el pedido y el pago bloqueados):

    | Lo que se encuentra | Qué hace | Pago | Pedido | Franja |
    |---|---|---|---|---|
    | El pedido ya no está `PENDING_PAYMENT`, o su retención ya no está vencida | Nada (D.9) | — | — | — |
    | Pago `PENDING` **sin referencia** y con el plazo de gracia vencido (intento a medio crear) | Cierra el intento (D.3, P6). En la siguiente pasada, si no queda otro pago pendiente, se cancela el pedido con la fila de "no hay pagos `PENDING` ni `PAID`" | `FAILED`, motivo "creación sin confirmar" | Sin cambios en esta pasada | Sin cambios en esta pasada |
    | Pago `PENDING`; Mercado Pago confirmó `canceled / canceled` | Cierra el intento y cancela el pedido | `CANCELLED` | `CANCELLED` | Se libera |
    | Pago `PENDING`; Mercado Pago confirmó `canceled / expired` | Cierra el intento y cancela el pedido | `EXPIRED` | `CANCELLED` | Se libera |
    | Pago `PENDING`; `failed / expired` **con las condiciones de A.18** | Cierra el intento y cancela el pedido (provisional, V1) | `EXPIRED` | `CANCELLED` | Se libera |
    | Pago `PENDING`; Mercado Pago confirmó `processed / accredited` | Aplica la aprobación (A.1; criterio común de D.10) | `PAID` | `CONFIRMED` | **Se conserva** |
    | Pago `PENDING`; Mercado Pago informó `processing / in_process` o `processing / pending_review_manual` | Aplica C2 (A.2) | Sigue `PENDING` | `PENDING_PAYMENT_NO_SLOT` | Se libera |
    | Pago `PENDING`; `action_required / waiting_retry`, **antes** del vencimiento del cobro más el margen | **Nada.** Espera (A.19). No genera la alerta de A.15 | Sin cambios | Sin cambios | **No se libera** |
    | Pago `PENDING`; `action_required / waiting_retry`, **después** del vencimiento del cobro más el margen | Aplica A.19 según las transacciones | Según A.19 | Según A.19 | Según A.19 |
    | Pago `PENDING`; `failed / failed`, `failed` con otro detalle, o `failed / expired` con todas las transacciones rechazadas pero sin cumplirse el vencimiento según los datos de la order | Aplica A.20 (provisional, V1) | Sigue `PENDING` | `PENDING_PAYMENT_NO_SLOT` | Se libera |
    | Pago `PENDING`; el cobro sigue `created`, la respuesta fue ambigua, el estado o detalle no está reconocido en este ADR, o Mercado Pago no respondió | **Nada.** Se reintenta en la siguiente pasada | Sin cambios | Sin cambios | **No se libera** |
    | No hay pagos `PENDING` ni `PAID` (nunca pagó, o todos los intentos terminaron cerrados, incluso si un aviso los cerró antes) | Cancela el pedido (A.12) | Sin cambios | `CANCELLED` | Se libera |
    | **Pago `PAID` y pedido `PENDING_PAYMENT`, y la consulta de la fase 1 confirmó `processed / accredited`** | **Repara:** completa la confirmación y registra un error operativo, porque se rompió el invariante D.10 | **No se toca** | `CONFIRMED` | **Se conserva** (sigue reservada) |
    | **Pago `PAID` y pedido `PENDING_PAYMENT`, pero Mercado Pago no confirma la aprobación** (otro estado, o no respondió) | **Nada.** Registra un error operativo para revisión manual. No confirma el pedido a ciegas | **No se toca** | Sin cambios | **No se libera** |
    | Pago `PENDING`; Mercado Pago devolvió `action_required / waiting_capture` | **Nada.** Error operativo y alerta (A.14) | Sin cambios | Sin cambios | **No se libera** |

    - **Por qué se verifica antes de reparar:** la reparación supone que `PAID` es una aprobación verificada con Mercado Pago. Si el estado pudo cambiarse a mano sin esa verificación, confirmar el pedido sería un error. La consulta de la fase 1 lo verifica; si no lo confirma, queda para revisión.
    - **Recuperación tras una caída:** si Mercado Pago canceló pero la aplicación se cayó antes de guardar, el pedido sigue `PENDING_PAYMENT` con la retención vencida, y la siguiente pasada lo vuelve a encontrar. Consulta a Mercado Pago, ve `canceled` y aplica la fila que corresponde, sin necesidad de volver a cancelar. Si mientras tanto un aviso cerró el pago, la fila "no hay pagos `PENDING` ni `PAID`" cancela el pedido.
    - **Convergencia:** mientras un pedido esté `PENDING_PAYMENT` con la retención vencida, el job lo vuelve a encontrar en cada pasada. Solo sale de ese grupo al quedar `CONFIRMED`, `CANCELLED` o `PENDING_PAYMENT_NO_SLOT`, y ninguna de esas salidas libera la franja dos veces. Las excepciones intencionales son los resultados desconocidos, que no liberan y a los 15 minutos de `hold_expires_at` generan una alerta (A.15), y la espera de `waiting_retry`, que tiene su propio plazo (A.19).
14. **`action_required / waiting_capture`: estado no soportado (P7, caso 3, aprobado el 2026-11-13).**
    - **Nuestra configuración:** usamos Checkout Pro mediante la API de Orders. Checkout Pro exige `processing_mode=manual`, pero eso **no equivale** a `capture_mode=manual`.
      - La guía "Crear y configurar una order de pago" de Checkout Pro (consultada el 2026-11-13) muestra una solicitud que omite `capture_mode` y cuya respuesta devuelve `automatic_async`. Para Checkout Pro solo menciona `automatic` (resultado binario) y `automatic_async` (flujos asíncronos).
      - La referencia de la API, "Crear order" (consultada el 2026-11-13), define `manual` como el modo que reserva el monto en la tarjeta para capturarlo después con `POST /v1/orders/{order_id}/capture`.
      - Nuestra integración no envía `capture_mode`, y nuestras orders de prueba devuelven `automatic_async` (V5). Por eso no esperamos ver `waiting_capture`.
    - **No se implementa la captura manual.**
    - **Si la consulta a Mercado Pago devuelve `action_required / waiting_capture`:**
      - no se modifica el pago ni el pedido;
      - no se libera la franja;
      - se registra un error operativo para revisión;
      - se emite una **alerta operativa**, porque la autorización puede tener fondos reservados en la tarjeta del cliente.
    - El mecanismo concreto de la alerta está pendiente (P11).
    - **Comprobación V5, hecha el 2026-11-13:** nuestras orders tienen `capture_mode: automatic_async`.
15. **Mercado Pago no responde al vencer la retención (P7, caso 4, aprobado el 2026-11-13).**
    - Mientras Mercado Pago no responda y no se pueda conocer el estado real del cobro, **no se libera la franja ni se modifican los estados internos** (A.13).
    - El job sigue reintentando la consulta en cada pasada.
    - Si el pedido sigue sin resolverse cuando han pasado **15 minutos desde `hold_expires_at`**, se genera una **alerta operativa**.
      - El tiempo se cuenta desde `hold_expires_at`, que está guardado en el pedido. Así, reiniciar el job o la aplicación no reinicia la espera.
      - Los 15 minutos son un ajuste en la base de datos, con 15 como valor inicial, para cambiarlo sin tocar el código. Es un valor de arranque, sin datos que lo respalden.
      - La alerta no se repite en cada pasada: un mismo pedido no genera notificaciones duplicadas.
    - **La alerta no libera la franja.** La regla sigue siendo no liberar mientras el resultado sea desconocido. La alerta solo pide que una persona lo revise.
    - **Por qué no se libera:** si Mercado Pago está caído para todos, ningún otro cliente puede pagar y retener la franja casi no le quita nada a nadie; si solo falla la consulta de ese cobro, el problema necesita una persona, no una regla automática.
    - El mecanismo concreto de la alerta, y cómo se evita duplicarla, está pendiente (P11).
    - **No aplica mientras dura la espera de A.19** (`waiting_retry`), que tiene su propio plazo y su propia alerta.
16. **Pedido sin franja cuyo pago termina sin aprobarse (P8, aprobado el 2026-11-13).**
    - Si el pedido está `PENDING_PAYMENT_NO_SLOT` y el pago que quedó pendiente (tras C2, A.19 o A.20) termina en un estado definitivo sin aprobación, **el pedido pasa a `CANCELLED`**.
    - El pago pasa al estado interno que corresponda al resultado definitivo **reconocido** de Mercado Pago:
      - `canceled / canceled` → `CANCELLED`;
      - `canceled / expired` → `EXPIRED`;
      - `failed / expired`, **con las condiciones de A.18** → `EXPIRED` (regla operativa provisional, 2026-11-14).
    - **`failed / failed`, y `failed` con otro detalle, no cancelan el pedido** mientras V1 siga abierta (A.20). El pedido sigue `PENDING_PAYMENT_NO_SLOT` y la conciliación lo sigue revisando (A.17).
    - **Solo se cancela con un estado definitivo verificado, o adoptado de forma explícita como regla operativa provisional** e identificado como tal en este documento. Hoy son los dos `canceled` de arriba (V2 y la prueba de vencimiento en el sandbox) y, como regla provisional, `failed / expired` (A.18). La lista no se amplía sin una de esas dos condiciones.
    - **La franja no se toca:** ya se liberó al pasar el pedido a `PENDING_PAYMENT_NO_SLOT`.
    - **No se permiten intentos nuevos** sobre ese pedido, porque su retención ya venció (A.9). Si el cliente quiere comprar igual, crea un pedido nuevo con el carrito que conserva el navegador.
    - **Quién lo resuelve:** el aviso de Mercado Pago puede iniciar la resolución, pero siempre se consulta el estado real a Mercado Pago (D.2) y se actualiza con el pedido bloqueado, en el orden pedido → pago (D.7). El job de A.13 **no** cubre este caso, porque solo busca pedidos `PENDING_PAYMENT`. También lo revisa la conciliación de A.17.
    - La notificación al cliente está pendiente (P11).
17. **Conciliación de pagos sin resolver (P18, aprobada el 2026-11-14).**
    - **Regla general, independiente de la pasarela.** Un proceso de conciliación revisa periódicamente, por si el aviso de la pasarela no llega o no se pudo procesar:
      - los pedidos `PENDING_PAYMENT_NO_SLOT`, para resolver el pago que quedó pendiente (A.2, A.19 y A.20);
      - los pagos `PENDING` de pedidos que ya no están `PENDING_PAYMENT` ni `PENDING_PAYMENT_NO_SLOT`, como el segundo intento que quedó abierto tras una aprobación tardía (A.21).
    - **Secuencia, para cada caso:**
      1. Consulta a la pasarela el estado real del pago, fuera de toda transacción y sin bloqueos (D.6).
      2. Abre una transacción.
      3. Bloquea el pedido y después el pago (D.7).
      4. Comprueba que el pedido y el pago siguen en el estado que motivó la revisión.
      5. Solo entonces aplica el resultado. Si un aviso ya lo resolvió, no sobrescribe nada.
    - **Qué aplica:**
      - **Aprobación verificada:** según el criterio común de D.10, A.21 y A.22, en la misma transacción que el pedido.
      - **El adaptador confirma que el intento terminó sin aprobación:** con el pedido `PENDING_PAYMENT_NO_SLOT`, se aplica A.16; con otro estado del pedido, solo se cierra el pago.
      - **Cualquier otro caso** (sin resolver, no reconocido, sin confirmar o sin respuesta): no cambia nada.
    - **Una transacción rechazada no es un intento cerrado.** Que una transacción termine rechazada no basta para cerrar nuestro pago. Ejemplos: la order de Mercado Pago en `action_required / waiting_retry`, que después se aprobó con una segunda transacción (V1), y el reintento de Wompi, que crea otra transacción con la misma referencia (P19).
    - **No libera franjas ni crea intentos.**
    - **Frecuencia:** cada hora. Es un ajuste en la base, con 1 hora de arranque.
    - **Alerta:** si un pedido sigue `PENDING_PAYMENT_NO_SLOT` sin resolverse 24 horas después del instante en que entró en ese estado (F), se genera una alerta interna.
      - Las 24 horas son un ajuste en la base, con 24 de arranque.
      - La alerta no cambia estados ni se repite en cada pasada. Su mecanismo está pendiente (P11).
      - *Recomendación sin aprobar:* los pedidos que llegaron por A.20 van en una revisión agrupada, no en una alerta individual.
    - **Alcance de D.2, D.3 y D.6:** en esta conciliación valen para cualquier pasarela.
    - **Por qué hace falta:** ninguna de nuestras integraciones garantiza un plazo de resolución, y los avisos pueden perderse. Mercado Pago no publica un plazo para Checkout Pro vía Orders ("menos de 2 días hábiles" es de Payments API). Wompi reintenta un aviso como máximo 3 veces en 24 horas.
    - **Límite aceptado:** no consulta los intentos ya cerrados. Una aprobación tardía de un intento cerrado solo se detecta si llega un aviso (A.21). Lo mitiga P20.
    - **Lo que queda en cada adaptador:** la traducción de estados, qué cierra un intento, qué se puede cancelar según el medio de pago y los reintentos propios de la pasarela (P19).
18. **`failed / expired`: el cobro venció con transacciones rechazadas (regla operativa provisional, aprobada el 2026-11-14).**
    - Se trata como vencimiento del cobro **solo si se cumplen las tres condiciones**:
      1. Mercado Pago informa estado `failed` y detalle `expired`.
      2. Con los datos de la propia order (`created_date` más `expiration_time`), el vencimiento ya pasó. Se compara con el reloj del servidor, sin margen. Si alguna de las dos fechas falta o no se puede leer, el resultado es "no reconocido", no A.20 (F, "El adaptador de la pasarela", punto 4; 2026-11-22).
      3. Ninguna transacción está aprobada, en proceso o con un valor no reconocido: todas son `failed`, o no hay ninguna.
    - **Efecto:** el pago pasa a `EXPIRED`, igual que con `canceled / expired`.
      - Con la retención vigente, el pedido sigue `PENDING_PAYMENT` y se puede crear otro intento (A.12).
      - Al vencer la retención, el pedido se cancela (A.13).
      - Con el pedido `PENDING_PAYMENT_NO_SLOT`, se cancela (A.16).
    - **Si falta alguna condición:**
      - si una transacción está aprobada, en proceso o con un valor no reconocido, es un **caso no reconocido**: no se libera la franja y hay alerta;
      - si todas las transacciones están rechazadas pero el vencimiento no se cumple según los datos de la order, se aplica A.20.
    - **Por qué es provisional:** se basa en lo visto en el sandbox (V1, 2026-11-14), no en la documentación de Checkout Pro, que no incluye ese detalle. Si Mercado Pago aprueba después un intento cerrado así, aplica A.21.
19. **`action_required / waiting_retry` (aprobada el 2026-11-14).**
    - **Mientras la retención siga vigente:** el pago sigue `PENDING` y la franja sigue reservada; no se crea otro intento (A.8); el cliente puede volver al mismo checkout (A.8 y A.23).
    - **Cuando vence la retención, el job espera** sin liberar la franja hasta que pase el vencimiento del cobro más un margen.
      - El margen es un ajuste en la base, con 15 minutos de arranque.
      - Lo normal es que, para entonces, la order ya esté `failed / expired` (A.18).
      - **La espera no depende de cancelar la order.** Pedir la cancelación es opcional, y su resultado no se usa como garantía (V6).
    - **Pasado el margen, si sigue en `waiting_retry`,** el job vuelve a consultar y decide según las transacciones:

      | Lo que encuentra | Pago | Pedido | Franja |
      |---|---|---|---|
      | La order pasó a `processed / accredited` | `PAID` | Según el criterio común de D.10 | Según D.10 |
      | Alguna transacción `processing` | Sigue `PENDING` | `PENDING_PAYMENT_NO_SLOT` (mismo efecto que C2, con motivo propio) | Se libera |
      | Todas las transacciones `failed` | Sigue `PENDING` | `PENDING_PAYMENT_NO_SLOT`, con el motivo "cobro abierto después de su vencimiento" | Se libera |
      | Una transacción aprobada con la order sin `processed`, un valor de transacción no reconocido, una respuesta ambigua o ninguna respuesta | Sin cambios | Sin cambios | **No se libera** |

    - **Valores de transacción reconocidos:** `failed` (rechazada), `processed` (aprobada) y `processing` (en proceso). Cualquier otro es no reconocido.
    - **Qué cuenta como aprobación:** la **order** en `processed / accredited`, nunca una transacción por sí sola (B y D.10).
    - En los tres casos de las filas 2 a 4 se genera una **alerta operativa**: que una order siga abierta después de su vencimiento no es lo esperado.
    - Una aprobación posterior deja el pedido en `PAID_WITHOUT_SLOT` (A.3).
    - **Supone un vencimiento del cobro corto** (F).
20. **`failed` sin cierre confirmado (regla operativa provisional, aprobada el 2026-11-14).**
    - Comprende `failed / failed`, `failed` con cualquier detalle que no sea `expired`, y `failed / expired` con todas las transacciones rechazadas pero sin cumplirse el vencimiento según los datos de la order (A.18).
    - **Mientras la retención siga vigente:** el pago sigue `PENDING`, no se crea otro intento y la franja sigue reservada.
    - **Al vencer la retención:** la franja se libera, el pedido pasa a `PENDING_PAYMENT_NO_SLOT` y el pago sigue `PENDING`, con el motivo "rechazado, sin cierre confirmado". No se permite otro cobro.
    - **No cancela el pedido** mientras V1 siga abierta (A.16). Lo revisa la conciliación (A.17).
    - Una aprobación posterior deja el pedido en `PAID_WITHOUT_SLOT` (A.3).
    - **No es C2:** tiene otro motivo y otro mensaje (A.23).
    - **Cuándo se revisa:** cuando se resuelva V1. Si `failed` resulta terminal, estos pedidos pasan a `CANCELLED` y esta regla se sustituye.
21. **Aprobación verificada de un intento cerrado (aprobada el 2026-11-14).**
    - Si Mercado Pago confirma `processed / accredited` (D.2) para un pago `EXPIRED`, `CANCELLED` o `FAILED`, el pago pasa a `PAID`. Es la excepción a A.8: el dinero llegó (ADR 0012, punto 10).
      - `FAILED → PAID` solo es posible si el pago tiene la referencia de Mercado Pago. Sin ella no se puede verificar (P6, P16).
    - Se hace con el pedido bloqueado y después el pago (D.7), con una actualización condicional sobre el estado cerrado esperado (D.8).
    - **El pedido sigue el criterio común de D.10**, igual que cualquier otra aprobación:

      | Estado del pedido al bloquearlo | Pago | Pedido | Franja | Además |
      |---|---|---|---|---|
      | `PENDING_PAYMENT`, con la franja asignada | `PAID` | `CONFIRMED` | Se conserva | Después de guardar, se intenta cancelar el otro intento abierto, sin depender del resultado |
      | `PENDING_PAYMENT_NO_SLOT` | `PAID` | `PAID_WITHOUT_SLOT` (A.3) | — | Igual que la fila anterior, si hay otro intento abierto |
      | `CANCELLED` | `PAID` | Sigue `CANCELLED` (A.6) | — | Error operativo y alerta. La florista decide si entrega o devuelve |
      | `CONFIRMED` o `PAID_WITHOUT_SLOT` | `PAID` | Sin cambios | — | Pago duplicado (A.22) |

    - **La cancelación del otro intento abierto (precisión del 2026-11-21).**
      - **Cuándo:** después de que la transacción que guarda el pago `PAID` y el pedido `CONFIRMED` o `PAID_WITHOUT_SLOT` termine correctamente, sin ningún bloqueo de la base tomado (D.6). Si esa transacción falla, no se cancela nada y el aviso responde 503 (D.4). *(Desde la precisión del 2026-11-23, más abajo, vale también si el pedido ya estaba pagado o cancelado: el momento es el mismo, después de guardar el pago.)*
      - **El otro intento se identifica dentro de la transacción**, con el pedido bloqueado, y la llamada usa su referencia después. Si todavía no tiene referencia (D.3), no se puede cancelar.
      - **No depende de la confirmación ni la deshace.** Si la cancelación falla, no responde o no se puede hacer, el pago y el pedido quedan como se guardaron y el aviso responde 200. Se registra un error operativo con el código público del pedido y el id y la referencia del otro intento, sin datos personales.
      - **Un reintento del aviso no vuelve a cancelar:** encuentra el pago `PAID` y no hace nada (D.4). La repetición es segura para la confirmación, pero la cancelación pendiente no se reintenta.
      - **También con el pedido ya pagado o cancelado (precisión del 2026-11-23, opción B):** si al aprobarse un intento el pedido ya estaba `CONFIRMED`, `PAID_WITHOUT_SLOT` o `CANCELLED` (las dos últimas filas de la tabla) y queda otro intento abierto, también se pide cancelarlo después del commit, con las mismas reglas. Ese enlace ya no sirve para nada bueno: un pago por ahí sería otro cobro de más (A.22). Pasa, por ejemplo, si una cancelación anterior no se confirmó y después se aprueba tarde otro intento cerrado. No evita un cobro que ya ocurrió: solo cierra el enlace que nadie pagó. Se descartó cancelar solo cuando el pedido queda `CONFIRMED` o `PAID_WITHOUT_SLOT`, que dejaba ese enlace abierto hasta su vencimiento (la conciliación de A.17 lo revisa, pero no lo cancela).
      - **Usa la misma cancelación que el job (A.13):** una llave nueva en cada llamada, con el código del pedido y el id del pago como prefijo, y una línea en el log por cada cancelación, salga bien o mal (2026-11-22).
    - **El vencimiento de la retención no interviene.** Con la retención vencida y la franja todavía asignada, se confirma (D.10, P15).
    - **El otro intento que siga `PENDING`**, porque la cancelación falló o no se pudo pedir, se resuelve por su cuenta. Su cobro vence a los 15 minutos de crearse, y cuando Mercado Pago lo informa cerrado, un aviso de ese intento o la conciliación (A.17) cierran el pago. Si se aprueba antes, aplica A.22. No se crea ningún pago nuevo.
    - **Límite aceptado:** solo se detecta si llega el aviso o una consulta (A.17).
22. **Pagos duplicados (aprobada el 2026-11-14).**
    - **Dos pagos internos aprobados en un mismo pedido.** Si un pedido ya `CONFIRMED` o `PAID_WITHOUT_SLOT` recibe otra aprobación verificada:
      - ese pago se registra como `PAID`;
      - el pedido no cambia;
      - se registra un error operativo y una alerta.

      La florista gestiona la devolución. **No hay devolución automática** (A.4 y A.7). Los duplicados entre pedidos distintos siguen como en A.7.
    - **Varias transacciones aprobadas dentro de una misma order de Mercado Pago.** Es otra anomalía. No se ha observado, y no se supone que Mercado Pago la permita ni que la impida.
      - **Nuestro pago se registra una sola vez:** pasa a `PAID` cuando la **order** está `processed / accredited`.
      - Nunca se cuentan transacciones ni se suman sus montos. El importe es el de nuestro pago (el del pedido).
      - Al registrar la aprobación, el adaptador revisa las transacciones. Si hay más de una aprobada, o la suma de las aprobadas supera el total de la order: el pago queda `PAID` igual, se registra un error operativo y una alerta, y la florista lo resuelve con la pasarela.
      - **Precisión del 2026-11-22:** también es anomalía que no haya **ninguna** transacción aprobada, o que falte o no se pueda leer un monto. Lo cobrado se mide con `paid_amount`, no con `amount` (F, "El adaptador de la pasarela", punto 1; H, #17).
      - La pregunta está incluida en P20.
23. **Mensajes al cliente según el motivo (criterio aprobado el 2026-11-14; los textos son orientativos).**
    - La página y el correo se basan en nuestro estado y su motivo, nunca en lo que trae la redirección desde la pasarela (D.2).
    - **Nunca se muestra "en revisión" si sabemos que la transacción fue rechazada.**
    - Se escribe "no se aprobó ningún pago", no "no se te cobró": algunos bancos muestran una retención temporal aunque el pago se rechace.

    | Situación | Mensaje orientativo |
    |---|---|
    | Aprobado (`CONFIRMED`) | "¡Listo! Tu pago se aprobó y tu pedido está confirmado para [franja]." |
    | Rechazo con la retención vigente (`waiting_retry`) | "Tu pago fue rechazado. Puedes intentarlo de nuevo, por ejemplo con otra tarjeta, antes de las HH:MM." Botón **Volver a pagar** al mismo checkout. HH:MM es el vencimiento del **cobro** (F), no el de la retención: después, el enlace ya no sirve |
    | El cobro venció con la retención vigente (intento `EXPIRED`) | "El enlace de pago venció. Puedes intentarlo de nuevo antes de las HH:MM." |
    | Pedido cancelado sin pago (`canceled`, `canceled / expired` o `failed / expired`) | "No se aprobó ningún pago y liberamos el horario que tenías reservado. Elige otro y te guardamos todo lo demás. Si ves un cobro aprobado en tu banco, escríbenos y lo revisamos." Botón **Elegir otro horario** (precisión del 2026-11-20, abajo) |
    | C2 (`processing`), y A.19 con una transacción en proceso | "Tu pago está en revisión. Liberamos tu horario; si se aprueba, la florista te contactará para coordinar la entrega." |
    | A.20 (`failed` sin cierre confirmado) y A.19 con todas las transacciones rechazadas | "Los intentos de pago registrados fueron rechazados y el tiempo de reserva terminó, por lo que liberamos tu horario. La plataforma de pago aún no ha confirmado el cierre de tu intento de pago anterior. Antes de realizar otro pago, comunícate con nosotros. Si ves una aprobación, avísanos para revisarla." |
    | Error al iniciar el pago (`FAILED`, sin referencia) | "No pudimos iniciar el pago. Intenta de nuevo." |
    | El pedido llegó al tope de intentos (A.9) | "Llegaste al máximo de intentos de pago para este pedido. Si quieres, haz un pedido nuevo." |
    | Pago pendiente de confirmación (el pago sigue `PENDING` y todavía no se aplica ninguna regla de la tabla: por ejemplo, el cliente vuelve del checkout antes de que llegue el aviso) | "Estamos confirmando el estado de tu pago. Te avisaremos por correo." |
    | `PAID_WITHOUT_SLOT` | "Recibimos tu pago. La florista te contactará para coordinar la entrega." |
    | Aprobación sobre un pedido `CANCELLED`, o pago duplicado | "Recibimos un pago adicional. La florista te contactará para resolverlo." |

    - En A.19 y A.20 **no se invita a crear otro pedido**, porque el intento anterior todavía podría admitir un pago. Sí se invita en A.18, porque se comprobó que el cobro venció.
    - **"Elegir otro horario" (precisión del 2026-11-20).** Cuando el pedido se cancela sin pago, el cliente lo vive como elegir otra hora, no como empezar de cero. El botón lo lleva al último paso con el carrito intacto y con lo que ya escribió (quién recibe, mensaje de la tarjeta, nota) precargado; solo elige día y hora y paga. **Por dentro es un pedido nuevo**: el cancelado no se reabre, porque `CANCELLED` es final (sección C) y reabrirlo obligaría a cambiar las reglas de estados, el job y el tope de intentos, con el riesgo de que un pago viejo se apruebe tarde y se confunda con el nuevo. Los datos para precargar los devuelve la consulta del pedido (pendiente 34).
    - Los mensajes a la florista corresponden a las alertas de A.14, A.15, A.17, A.19, A.21 y A.22. El mecanismo de envío está pendiente (P11).

### B. Máquina de estados del pago

**Estados internos:** `PENDING`, `PAID`, `FAILED`, `EXPIRED`, `CANCELLED` (ADR 0003) y `REFUNDED` (nuevo, por la decisión A.4).

| Origen → destino | Qué la provoca | Condiciones | ¿Reversible? | Situación |
|---|---|---|---|---|
| (nuevo) → `PENDING` | Iniciar un pago | El pedido está `PENDING_PAYMENT`, su retención no venció, no tiene otro pago `PENDING` (ADR 0014, punto 3) y no llegó al tope de intentos (A.8 y A.9) | — | Aprobada |
| `PENDING → PAID` | Mercado Pago confirma la aprobación al consultarle (`processed / accredited`) | El pago está `PENDING`; el estado se consulta a la pasarela, nunca se toma del aviso | No (solo puede pasar a `REFUNDED`) | Aprobada |
| `PENDING → EXPIRED` | Mercado Pago confirma que ya no se puede pagar: `canceled / expired`, o `failed / expired` con las condiciones de A.18 | El pago está `PENDING` (ADR 0012, punto 9) | Solo a `PAID` (A.21) | Aprobada; `failed / expired` es provisional (A.18) |
| `PENDING → FAILED` | Falla al crear el cobro en la pasarela (`markFailed`), incluida la creación sin confirmar y el intento a medio crear (D.3). **`failed / failed` de Mercado Pago no lleva aquí** (A.20) | El pago está `PENDING` (actualización condicional, D.8) | Solo a `PAID`, si tiene referencia (A.21) | Aprobada (P5 y P6). El motivo se guarda aparte: "rechazada por la pasarela" o "creación sin confirmar" |
| `PENDING → CANCELLED` | Mercado Pago confirma `canceled / canceled` (por ejemplo, tras la cancelación del job en A.13 o del cambio de opción en P13) | El pago está `PENDING` (actualización condicional, D.8) | Solo a `PAID` (A.21) | Aprobada (A.13, A.16, D.4 y P13). Un `canceled` con otro detalle es no reconocido (P14) |
| `EXPIRED`, `CANCELLED` o `FAILED` → `PAID` | Mercado Pago confirma `processed / accredited` para un intento cerrado | Consulta verificada (D.2); pedido y pago bloqueados (D.7); actualización condicional (D.8); `FAILED` solo con referencia | No (solo a `REFUNDED`) | **Aprobada (A.21), excepción a A.8** |
| `PAID → REFUNDED` | Mercado Pago informa un reembolso total (`refunded`) | El pago está `PAID` | No | Aprobada (A.4) |

- **Ningún otro cambio es válido.** Un estado final no cambia, salvo `PAID → REFUNDED` y la aprobación verificada de un intento cerrado (A.21). Pasar al mismo estado es un error.
- **"En revisión" no es un estado interno.** Es un pago `PENDING` cuyo estado del proveedor dice revisión (A.5 y regla D.1).
- **Un pago `PENDING` puede tener distintos motivos:** en revisión (C2), en espera de reintento o cobro abierto después de su vencimiento (A.19), o rechazado sin cierre confirmado (A.20). El motivo **no es un estado interno**: se guarda aparte (D.1 y F).
- **No hay estado `UNKNOWN`** (P6, D.3), **ni dos estados de falla** (P5): un solo `FAILED`, con su motivo aparte.

### C. Máquina de estados del pedido

**Estados:** `PENDING_PAYMENT`, `CONFIRMED`, `CANCELLED`, `PAID_WITHOUT_SLOT` (ADR 0012) y `PENDING_PAYMENT_NO_SLOT` (nuevo, por la decisión A.2).

| Origen → destino | Qué la provoca | Condiciones | Franja | ¿Reversible? | Situación |
|---|---|---|---|---|---|
| (nuevo) → `PENDING_PAYMENT` | Crear el pedido | Hay cupo en la franja | Se reserva | — | Aprobada (ya existe) |
| `PENDING_PAYMENT → CONFIRMED` | Un pago pasa a `PAID`, desde `PENDING` o desde un intento cerrado (A.21) | El pedido está `PENDING_PAYMENT` y tiene la franja asignada, con el bloqueo puesto (D.10). Vale también con `hold_expires_at` vencido, mientras la franja no se haya liberado | Se conserva | No automáticamente | Aprobada (A.1, D.10). P15 resuelta |
| `PENDING_PAYMENT → PENDING_PAYMENT_NO_SLOT` | El job, al vencer la retención: C2 (A.2), `waiting_retry` pasado el margen (A.19) o `failed` sin cierre confirmado (A.20) | El pedido sigue `PENDING_PAYMENT` y la retención sigue vencida, revisados con el bloqueo puesto (D.9) | Se libera | No | A.2 y A.19 aprobadas; A.20 provisional. Otros estados del proveedor: A.13 a A.15 |
| `PENDING_PAYMENT_NO_SLOT → PAID_WITHOUT_SLOT` | El pago pasa a `PAID` | El pedido está `PENDING_PAYMENT_NO_SLOT` | Ninguno (ya estaba libre) | No automáticamente | Aprobada (A.2 y A.3) |
| `PENDING_PAYMENT → CANCELLED` | El job: vence la retención sin pago aprobado ni pendiente (A.12), incluido el cierre por `failed / expired` (A.18) | El pedido sigue `PENDING_PAYMENT` y su retención sigue vencida al revisarlos con el bloqueo puesto (D.9) | Se libera | No (A.6) | Aprobada. Un intento sin pago no la provoca (A.10 y A.12). Con un pago todavía pendiente: A.13 a A.15 |
| `PENDING_PAYMENT_NO_SLOT → CANCELLED` | El pago pendiente termina en un estado definitivo reconocido, o en uno adoptado como regla provisional, sin aprobación (A.16, A.18) | El pedido está `PENDING_PAYMENT_NO_SLOT`; consulta real a Mercado Pago; pedido bloqueado | Ninguno (ya estaba libre) | No (A.6) | Aprobada (A.16). La revisan el aviso y la conciliación (A.17) |
| `PAID_WITHOUT_SLOT → ?` | Gestión de la florista | — | — | — | **Pendiente: P10** |
| `CONFIRMED → ?` | — | — | — | — | Este ADR no define salidas. El reembolso no lo cambia (A.4) |
| `CANCELLED → (ninguno)` | — | — | — | — | Aprobada (A.6). Un pago puede pasar a `PAID` con el pedido `CANCELLED` (A.21); el pedido no cambia |

### D. Reglas de arquitectura (aprobadas como concepto; su cumplimiento se verifica al implementar)

1. **El estado del proveedor se guarda aparte del estado interno.** El pago guarda el último estado informado por Mercado Pago en un campo separado. No se crea un estado interno por cada estado del proveedor. La traducción entre los dos no es uno a uno; la tabla completa está pendiente (P14).
2. **El estado siempre se consulta a la pasarela.** Nunca se toma del cuerpo del aviso (ADR 0003 y 0014, punto 5). Un aviso solo dice "consulta este cobro".
3. **No recibir respuesta no es un fallo.** Si Mercado Pago no responde (por ejemplo, por un tiempo agotado), no se puede suponer que el pago falló: el proveedor pudo haberlo creado o procesado.
   - **Al consultar o cancelar un cobro:** no se cambia ningún estado y se reintenta después (A.13, A.15 y A.17).
   - **Al crear el cobro (P6, aprobada el 2026-11-14):** el intento se cierra como `FAILED`, con el motivo "creación sin confirmar". No se afirma que Mercado Pago no lo creara: se cierra **nuestro intento** porque nadie puede pagarlo. La URL de pago solo llega al cliente después de guardarla (`attachCheckout`), y solo se obtiene con nuestra credencial y el id de la order, que no recibimos. Si Mercado Pago lo creó, esa order no tiene quien la pague y vence sola.
   - **Intento a medio crear:** un pago `PENDING` **sin referencia** que lleva más que un plazo de gracia (por ejemplo, porque la aplicación se cayó entre crear el cobro y guardarlo) se cierra igual, como `FAILED` con el motivo "creación sin confirmar", con una actualización condicional (D.8).
     - Lo cierran el inicio de un pago nuevo, para que el cliente no quede bloqueado, y el job (A.13).
     - El plazo de gracia es de 1 minuto. Tiene que ser mayor que la espera máxima con la pasarela (hoy 5 s de conexión y 15 s de lectura), así que va en la configuración, junto a esos tiempos, y no en la base de datos.
   - **Por qué vale, y cuándo no (precisado el 2026-11-15):**
     - Esta regla aplica porque crear una order en Checkout Pro no realiza el cobro. La creación únicamente genera la order y su `checkout_url`. El dinero se mueve cuando el comprador accede al checkout y completa el pago.
     - Si la respuesta de creación se pierde antes de entregar la `checkout_url` al comprador, y esta no queda expuesta por otro medio, la order creada no tiene una vía de pago accesible para él. El intento interno puede cerrarse como `FAILED`, con motivo "creación sin confirmar", y permitir un nuevo intento. La order anterior queda sujeta a su vencimiento configurado.
     - Esta regla no aplica a integraciones que cobran al crear la operación. Por ejemplo, una operación directa con tarjeta mediante Checkout API o una transacción directa de Wompi. En esos escenarios, una creación sin confirmar debe conciliarse con la llave de idempotencia o la referencia antes de crear otro intento. La integración correspondiente necesitará su propia decisión.
     - **Para que esta regla siga valiendo, la `checkout_url` solo se entrega al comprador después de guardarla con el intento (`attachCheckout`), y no se escribe en logs ni en mensajes de error.** Si un cambio futuro la expusiera antes, esta regla deja de aplicar y habría que conciliar antes de reintentar.
   - **No existe un estado `UNKNOWN`.** La máquina de estados y el índice de un solo pago `PENDING` (migración V8) no cambian.
   - Esos intentos no cuentan para el tope de A.9, porque no tienen referencia.
   - Si Mercado Pago creó la order "fantasma", sus avisos llegan con un id que no conocemos (P16). Nunca crean un pago.
4. **Avisos idempotentes: la regla central del aviso (P4, aprobada el 2026-11-15).** Los avisos de la pasarela pueden repetirse o llegar desordenados. Procesar un aviso repetido no repite sus efectos: ni el cambio de estado, ni la liberación de la franja, ni el aviso a la florista o al cliente. La misma regla la usa la conciliación (A.17).
   - **Secuencia:**
     1. Validar la firma del aviso (ADR 0003 y 0014). **Si la firma es inválida o falta** (P16, parte 3, aprobada el 2026-11-15): se responde **401**, no se consulta a la pasarela, no se procesa nada y se registra en el log.
        - Así, si el aviso era real y nuestra clave estaba mal configurada, la pasarela lo sigue reenviando, y al corregir la clave se procesa solo. Responder 200 haría perder avisos reales sin enterarnos.
        - Si se repiten muchos avisos con firma inválida seguidos, se genera una alerta, porque probablemente la clave está mal configurada (P11).
        - **El token y la clave de los avisos van juntos: las dos o ninguna** (decisión 7 del paso 4, 2026-11-24; antes decía "sin clave, se rechazan todos los avisos y se registra un error al arrancar"). Con solo una, la aplicación no arranca. Sin ninguna, no se ofrece Mercado Pago y todo aviso se rechaza con 401. Nada se acepta sin verificar.
        - **Por ahora no se limita la antigüedad del aviso** (el `ts` de la firma). No se sabe si la pasarela lo renueva en cada reintento, y un límite podría rechazar reintentos legítimos. Un aviso repetido no hace daño (D.4). V8 no lo pudo responder en el sandbox (Mercado Pago no reenvió el aviso); se revisa con el pendiente 67.
        - Aunque un aviso falso pasara, no podría cambiar el estado de un pago, porque el estado siempre se consulta a la pasarela (D.2). La firma protege sobre todo de que alguien nos obligue a hacer consultas sin fin.
     2. Buscar nuestro pago por la pasarela y la referencia del cobro. **Si la referencia es desconocida** (P16, parte 2, aprobada el 2026-11-15): se responde 200, se registra en el log con su id, **no se consulta a la pasarela y nunca se crea un pago**.
        - Casos: una order "fantasma" de una creación sin confirmar (D.3); un aviso de order creada que llega antes de guardar la referencia (`attachCheckout`), cuando el cliente todavía no tiene el enlace; o una order ajena a la tienda en la misma cuenta.
        - En ninguno hay dinero en juego: nadie puede pagar una order cuyo enlace no entregamos. Responder con un error solo haría que la pasarela lo reenviara sin final, sin un pago que actualizar.
        - Vale por la misma razón que D.3: crear el cobro no cobra. Si una pasarela cobra al crear la operación, esta regla se revisa con su propia decisión.
     3. Consultar el estado real a la pasarela, fuera de toda transacción (D.2 y D.6). Si no responde, no se cambia nada y se contesta con un error para que la pasarela reintente (D.3). Una respuesta anómala (un 4xx, un 200 que no es JSON u otro `id`) cuenta como "no responde" (F, "El adaptador de la pasarela", punto 2; 2026-11-22).
     4. El adaptador traduce lo consultado a uno de cinco resultados, siempre con el par exacto de estado y detalle. Los valores tienen que cumplir un formato, y si no, el resultado es "no reconocido" (F, "El adaptador de la pasarela", punto 1):
        - **aprobado:** `processed / accredited`;
        - **cerrado:** `canceled / canceled`, `canceled / expired`, o `failed / expired` con las condiciones de A.18;
        - **reembolsado:** `refunded / refunded`;
        - **sin cambio:** `created` sin detalle o `created / created` (Mercado Pago no envía el detalle de una order recién creada, aunque su documentación diga `created`; ver H, comprobaciones del 2026-11-22), `processing / in_process`, `processing / pending_review_manual` (A.2), `action_required / waiting_retry` (A.19), o `failed` sin cierre confirmado (A.20);
        - **no reconocido:** cualquier otro par, incluidos `action_required / waiting_capture` (A.14), un `canceled` o un `processing` con otro detalle (A.2, P14) y `processed / partially_refunded` (P14).
     5. En una transacción, bloquear el pedido y después el pago (D.7), releer los dos y aplicar la tabla de abajo, con actualizaciones condicionales (D.8).
     6. Los efectos hacia afuera (avisos al cliente o a la florista) solo salen si **en esta transacción** hubo un cambio de estado. Mientras no exista su mecanismo (P11), se registran en el log.
     7. Contestar 200 después de guardar; 503 si la transacción falló o se llegó a un tiempo máximo (ver "Cómo se procesa y en cuánto tiempo", más abajo).

   - **Tabla de decisión:**

     | Nuestro pago | Resultado | Qué hace |
     |---|---|---|
     | `PENDING` | Aprobado | `PAID`; el pedido según el criterio común de D.10; revisión de varias transacciones aprobadas en la order (A.22) |
     | `PENDING` | Cerrado | `EXPIRED` o `CANCELLED`, según el resultado. El pedido: si está `PENDING_PAYMENT_NO_SLOT`, pasa a `CANCELLED` (A.16); si está `PENDING_PAYMENT`, no cambia y lo decide el job al vencer la retención (A.12); si ya está `CONFIRMED` o `PAID_WITHOUT_SLOT` (un segundo intento tras A.21), solo se cierra el pago |
     | `PENDING` | Sin cambio | Solo se actualiza el estado del proveedor (D.1) |
     | `PENDING` | Reembolsado | No cambia nada; error operativo y alerta. Provisional hasta resolver P9 |
     | `PENDING` | No reconocido | No cambia nada; error operativo y alerta (A.14) |
     | `EXPIRED`, `CANCELLED` o `FAILED` con referencia | Aprobado | A.21 |
     | `EXPIRED`, `CANCELLED` o `FAILED` | Cualquier otro | Nada |
     | `PAID` | Reembolsado | `REFUNDED`; el pedido no cambia (A.4) |
     | `PAID` | Aprobado | Nada: es un aviso repetido |
     | `PAID` | Sin cambio o no reconocido (por ejemplo, `processed / partially_refunded` o un contracargo) | No cambia nada; error operativo y alerta si es no reconocido (P14) |
     | `PAID` | Cerrado | No cambia nada; error operativo y alerta (una order aprobada no debería pasar a cerrada) |
     | `REFUNDED` | Cualquiera | Nada |

   - **El aviso nunca libera una franja.** Liberar es solo del job (A.13 y D.9). Así, un aviso repetido no puede liberarla dos veces.
   - **Los avisos desordenados o viejos no afectan,** porque siempre se usa el estado actual que devuelve la consulta.
   - **Las alertas que no vienen de un cambio de estado no se duplican:** un mismo pago con el mismo motivo genera una sola alerta, aunque lleguen varios avisos. El mecanismo está en P11.
   - **Reemplaza el ADR 0014, punto 5** ("si el pago ya no está pendiente, el aviso se ignora"): no se ignoran los reembolsos ni las aprobaciones de intentos cerrados.
   - **Cómo se procesa y en cuánto tiempo (P16, parte 1, aprobada el 2026-11-15).**
     - **Lo que exige Mercado Pago** (página de avisos de Orders, consultada el 2026-11-15): responder 200 o 201 en un máximo de 22 segundos. Si no respondemos a tiempo, o respondemos con un error, reintenta cada 15 minutos; después del tercer intento espacia los envíos, pero sigue enviando. No documenta cuándo se detiene.
     - **Se procesa dentro de esos 22 segundos (opción A).** Mercado Pago actúa como nuestra cola de reintentos: si algo falla, respondemos con un error y el aviso vuelve a llegar.
     - **Tiempos máximos de cada paso**, para que la suma quede por debajo de 22 segundos:

       | Paso | Tiempo máximo |
       |---|---|
       | Conectar con la pasarela para consultar | 3 s |
       | Respuesta de la pasarela a la consulta | 8 s |
       | Conseguir una conexión a la base | 3 s |
       | Esperar el bloqueo del pedido o del pago | 5 s |
       | **Total en el peor caso, contando una espera de cada una** | **unos 19 s** |

       - **Corrección del 2026-11-22: el peor caso real es de unos 27 s.** La tabla cuenta una espera de conexión y una de bloqueo, pero el aviso tiene dos de cada una:
         - dos esperas de conexión, de 3 s cada una: una para buscar el pago por su referencia, antes de consultar (paso 2), y otra para la transacción (paso 5). No se pueden juntar: la búsqueda va antes de la consulta, y no se puede tener una conexión ocupada mientras se espera a la pasarela (D.6);
         - dos esperas de bloqueo, de 5 s cada una: la del pedido y la del pago.

         En total: 3 + 3 + 8 + 3 + 5 + 5 = 27 s. **Se acepta**, con la misma razón que la excepción de abajo: lo que se guardó queda guardado, y el reenvío encuentra el pago resuelto y no hace nada. Para llegar a 27 s tienen que juntarse un grupo de conexiones lleno dos veces, una pasarela lenta y los dos bloqueos ocupados. Se descartaron un solo presupuesto de 5 s para los dos bloqueos (más código, y el peor caso queda en unos 22 s, justo en el límite) y bajar los tiempos (sin datos que lo justifiquen; el aviso se rendiría más seguido). El pendiente 56 mide si pasa en la práctica.
       - **Excepción aceptada (decisión del 2026-11-21):** la cancelación de A.21 va después de guardar y antes de responder, con los mismos tiempos que la consulta (3 s y 8 s). En el peor caso el aviso pasa de los 22 s. No hay daño, porque el reintento encuentra el pago `PAID` y no hace nada. Se descartaron los tiempos más cortos (la cancelación fallaría justo cuando la pasarela está lenta) y el trabajo en segundo plano (complejidad nueva para un caso raro). El detalle está en A.21.
       - Son valores técnicos: van en la configuración, no en la base de datos, y se ajustan con lo que se vea en producción.
         - **Desde el 2026-11-22, todos están en `application.yaml`:** los cuatro tiempos de Mercado Pago (`payment.mercadopago.creation-connect-timeout`, `creation-read-timeout`, `status-connect-timeout` y `status-read-timeout`), el del bloqueo (`payment.resolution.lock-timeout`) y el de la conexión. Antes, los de Mercado Pago estaban fijos en el adaptador, y la revisión de la gracia de D.3 usaba una copia a mano de 5 + 15 s que no seguía un cambio. Ahora la gracia se compara al arrancar con la suma real de los dos tiempos de crear, y un tiempo que falta o no es mayor que cero no deja arrancar la aplicación.
       - **Precisión del 2026-11-20: cómo se aplican la conexión y el bloqueo.**
         - **Conexión, 3 s:** `spring.datasource.hikari.connection-timeout`, para toda la aplicación. Es solo la espera por una conexión del grupo, no un límite para las consultas. Si el aviso no la consigue, responde 503 sin cambiar nada. El efecto en el resto se mide en el pendiente 56; si perjudica, se evalúa un grupo exclusivo para el aviso.
           - **Al programarlo (2026-11-22):** Hikari solo acepta milisegundos (`3000`; con `3s` la aplicación no arranca). Hikari usa el mismo valor como tiempo máximo para abrir una conexión nueva con PostgreSQL: si la base tarda más de 3 s en aceptarla, falla. Comprobado con una prueba: con la única conexión del grupo ocupada, otra transacción se rinde hacia los 3 s.
         - **Bloqueo, 5 s:** solo en los bloqueos del procesamiento del aviso (pedido y pago), que también usará la conciliación (A.17), con la pista estándar de JPA `jakarta.persistence.lock.timeout`, sin SQL nativo en nuestro código. El bloqueo al iniciar un pago no cambia. Se verifica con pruebas en PostgreSQL real:
           - la espera del bloqueo falla aproximadamente a los 5 s, sin esperar a que se libere el bloqueo;
           - no deja cambios y el aviso responde 503;
           - el límite no queda en la conexión cuando se reutiliza;
           - el bloqueo del pago se prueba aparte.

           Si Hibernate no respetara la pista, la alternativa se decide antes de usarla.
         - **Lo que se comprobó al programarlo (2026-11-22; código del paso 3, tanda 1):**
           - **Hibernate 7.4.5 sí respeta la pista, y en PostgreSQL la aplica por dentro con `SET LOCAL`** (visto en sus clases `PostgreSQLLockingSupport` y `LockTimeoutHandler`): antes del `SELECT … FOR UPDATE` lee el valor actual (`select current_setting('lock_timeout', true)`), pone `set local lock_timeout = <ms>`, y después de conseguir el bloqueo vuelve a dejar el valor que había. Si la espera se agota, la transacción se deshace y el `SET LOCAL` se va con ella. **Aprobado el 2026-11-22**: lo ejecuta Hibernate, no nuestro código, y el valor es un número de milisegundos, sin texto que inyectar. PostgreSQL no tiene otra forma de limitar la espera dentro del mismo `SELECT … FOR UPDATE`.
           - En PostgreSQL real, el bloqueo se rindió a los 5039 ms con el error `55P03`. Llega como `PessimisticLockException` de JPA, con `LockTimeoutException` de Hibernate dentro, pero no siempre a la misma profundidad: si la fila no se había leído antes en la transacción, es la causa directa; si ya se había leído, hay una capa más en medio (`PessimisticEntityLockException`). *(Corrección del 2026-11-22: la primera versión solo miraba la causa directa, y en el segundo caso salía `CannotAcquireLockException` de Spring; lo encontró una prueba.)* Por eso el helper `shared/infra/persistence/LockTimeouts` busca en toda la cadena de causas, y el adaptador lanza `OrderLockTimeoutException` o `PaymentLockTimeoutException`. En los dos casos la espera se corta a tiempo y `lock_timeout` vuelve a 0 después. Un interbloqueo (`40P01`, que PostgreSQL detecta en 1 s) no se disfraza de tiempo agotado: sale tal cual.
           - Con una sola conexión en el grupo, después de un tiempo agotado y después de un bloqueo conseguido, la misma conexión vuelve a tener `lock_timeout` en 0, también dentro del resto de la transacción.
           - En JPA, una espera de 0 significa "no esperar" (NOWAIT) y -1, "esperar sin límite". Por eso la configuración y los adaptadores solo aceptan de 1 ms hasta el entero más grande de milisegundos; un valor menor que 1 ms se redondearía a 0.
           - El valor viene de la configuración, así que el bloqueo se pide con `EntityManager.find(…, PESSIMISTIC_WRITE, {lock.timeout})` y no con una anotación, que solo admite un valor fijo.
       - La espera al **crear** el cobro (5 s de conexión y 15 s de respuesta) no cambia: ahí espera el cliente, no la pasarela.
       - Si se llega a cualquiera de estos límites, se responde **503** y no se cambia nada. La pasarela reintenta, y si el aviso no llega nunca, el job y la conciliación terminan resolviendo el pago (A.13 y A.17).
     - **Requisito de diseño: la recepción del aviso va separada de su procesamiento.**
       - **Recepción** (adaptador de entrada HTTP): valida la firma, lee la pasarela y la referencia del cobro, llama al procesamiento y traduce el resultado a la respuesta HTTP. Es lo único que sabe de HTTP.
       - **Procesamiento** (un servicio de aplicación): recibe "pasarela + referencia del cobro" y aplica esta regla D.4 (consulta, traducción, bloqueos, tabla de decisión y efectos). No sabe de HTTP ni de quién lo llamó.
       - Así, el mismo procesamiento lo usan el aviso, la conciliación (A.17) y, si se adopta, la opción B.
     - **Opción B, para más adelante: responder primero y procesar después.**
       - **Cómo sería:** la recepción guarda el aviso en una tabla de avisos recibidos y responde 200 de inmediato; un proceso programado recorre esa tabla, llama al **mismo** servicio de procesamiento y reintenta los que fallen.
       - **Por qué sería bueno:**
         - siempre respondemos a tiempo, aunque la pasarela o la base estén lentas;
         - la confirmación de un pedido no queda esperando los 15 minutos del siguiente reintento de la pasarela;
         - los reintentos los controlamos nosotros (frecuencia, límite y alerta), en lugar de depender de una política de la pasarela que no documenta su final;
         - deja un registro propio de cada aviso recibido, útil para revisar casos raros.
       - **Cuándo conviene pasar a B:** si en producción hay avisos que se acercan o pasan de los 22 segundos, o confirmaciones que se retrasan por esa causa, o si se quiere controlar los reintentos.
       - **Qué cuesta, con el requisito de separación cumplido:** una migración para la tabla, cambiar la recepción para que guarde y responda, el proceso programado con sus reintentos, y sus pruebas. Más o menos un PR pequeño. El PR 3 trae la infraestructura de procesos programados del job, así que después del PR 3 es más barato.
       - **Qué no cambia:** la tabla de decisión, el criterio común de D.10, los bloqueos, la conciliación y las pruebas del procesamiento.
5. **Lo que debe pasar junto, pasa junto (ADR 0014, punto 4, tipo 1).** El cambio del pago, el cambio del pedido y la liberación de la franja van en una sola transacción. Si un paso falla, no queda ninguno.
6. **Las llamadas a Mercado Pago van fuera de las transacciones** (ADR 0014, punto 4 y precisión del 2026-11-12). Primero se consulta o se actúa en la pasarela; después se abre una transacción corta.
7. **Orden de bloqueo: pedido → pago → franja.** Todo proceso que modifique un pago o un pedido toma los bloqueos de fila en ese orden. El pedido es el punto de encuentro, porque un pedido puede tener varios pagos.
8. **Actualizaciones condicionales de una sola fila.** `attachCheckout` y `markFailed` actualizan solo si el pago sigue en el estado esperado, sin reescribir la fila entera, para no pisar un estado que otro proceso ya cerró.
9. **El job revisa el pedido antes de liberar (precisada el 2026-11-13).**
   - Después de tomar el bloqueo del pedido, dentro de la transacción y antes de liberar la franja, el job vuelve a comprobar **el estado del pedido y `hold_expires_at`**.
   - Si el pedido ya no está `PENDING_PAYMENT`, o si su retención ya no está vencida (porque un intento nuevo la extendió), no libera.
   - Tampoco libera ni cancela un pedido `PENDING_PAYMENT` con `no_slot_since` lleno (D.10, precisión del 2026-11-20).
   - Nunca decide con lo que leyó antes de tomar el bloqueo.
   - Junto con A.9 y A.11, crear un intento y liberar la franja se excluyen: crear un intento exige la retención vigente, liberar exige la retención vencida, y las dos comprobaciones se hacen con el mismo bloqueo del pedido.
10. **Invariante: una aprobación y la transición de su pedido se guardan juntas (aprobado el 2026-11-13; precisado el 2026-11-14).**
    - Al terminar cualquier transacción, nunca hay un pago `PAID` cuyo pedido esté en `PENDING_PAYMENT` o en `PENDING_PAYMENT_NO_SLOT`.
    - **`PAID` significa aprobación verificada con la pasarela:** solo se escribe después de consultarla (D.2).
    - **Criterio común para decidir el pedido (aprobado el 2026-11-14).** El aviso, el job y la conciliación usan la misma regla, con intentos abiertos o cerrados.
      - Con el pedido bloqueado, se vuelve a leer su estado.
      - **Decide si la franja sigue asignada, no si venció la retención:** `PENDING_PAYMENT` → `CONFIRMED`, y conserva la franja; `PENDING_PAYMENT_NO_SLOT` → `PAID_WITHOUT_SLOT`.
      - La retención es el plazo para crear intentos (A.9) y para que el job libere la franja (D.9). No es la propiedad de la franja: mientras no se libera, la franja sigue contada para el pedido.
      - **Comprobación defensiva:** si el pedido está `PENDING_PAYMENT` pero no tiene la franja asignada, el invariante de D.5 está roto. No se confirma; se registra un error operativo para revisión manual.
      - **Precisión del 2026-11-20: cómo se comprueba y qué pasa si falla.**
        - No hay un registro por pedido: la franja solo cuenta los cupos ocupados (`booked`). Por eso se deduce del pedido: `PENDING_PAYMENT` con `no_slot_since` vacío tiene la franja; `PENDING_PAYMENT` con `no_slot_since` lleno rompe el invariante de D.5 (distinto del de D.10, que trata un pago `PAID` con el pedido pendiente, y cuya reparación no aplica aquí).
        - `no_slot_since` se anota una sola vez, en la transición a `PENDING_PAYMENT_NO_SLOT`, en la misma transacción que libera la franja (D.5), y ningún código la borra ni la cambia después. No se anota al cancelar (A.12): significa "entró en `NO_SLOT`" (A.17), no "liberó la franja".
        - **Si falla:** no se cambia nada. El pago no cambia de estado (sigue `PENDING`, o cerrado si era un intento cerrado, A.21), no se guarda el estado del proveedor y el pedido no cambia. Se registra un error operativo, con el código público del pedido, el id del pago y la referencia del cobro, sin datos personales. La transacción se deshace y el aviso responde 503. No se marca `PAID`, porque dejaría un pago `PAID` con el pedido pendiente.
        - **La misma comprobación vale para el job antes de liberar (D.9, PR 3):** un pedido `PENDING_PAYMENT` con `no_slot_since` lleno no se libera de nuevo ni se cancela; se registra el mismo error operativo.
        - **Recuperación:**
          - Depende de los reintentos de Mercado Pago, sin intervalo ni plazo garantizados. El código procesa el siguiente reintento en cuanto la comprobación pasa, aunque los cupos sigan mal: por eso quien corrige debe resolver la inconsistencia real, no solo lo que mira la comprobación.
          - La corrección manual revisa juntos el estado del pedido, `no_slot_since` y los cupos de la franja, y los deja coherentes entre sí, según la máquina de estados (sección C) y D.5.
          - Como el contador no dice de quién son los cupos, se compara `booked` con la suma de los cupos de los pedidos de esa franja que deberían tenerlos.
          - Ejemplo: si la marca está anotada, los cupos del pedido ya no están contados y el pedido no se había cancelado, el estado coherente es `PENDING_PAYMENT_NO_SLOT`; si ya se había cancelado (A.16), es `CANCELLED`. Se distingue por sus pagos: si todos están cerrados, se había cancelado (A.16); si uno sigue `PENDING`, estaba en `PENDING_PAYMENT_NO_SLOT`.
          - Nunca se borra la marca ni se cambia solo el estado para que pase la comprobación.
          - La conciliación (A.17, PR 3) es una segunda vía para detectarlo y reintentarlo. Ni ella ni el job resuelven mientras la inconsistencia siga, porque usan el mismo punto de decisión (D.10).
        - **Limitación:** no detecta cambios manuales en la base (el contador de la franja, volver de `CANCELLED` a `PENDING_PAYMENT` o borrar la marca) ni un error de código que libere sin cambiar el estado. Lo segundo lo previenen D.5 y sus pruebas; los cambios manuales quedan fuera de toda comprobación automática. Detectarlos todos exigiría registrar las reservas por pedido en la agenda: es una decisión propia, fuera del PR 2.
      - La ventana en que se confirma con la retención vencida es lo que tarda el job en liberar: su frecuencia, la espera de A.19 y los casos que no liberan (A.14, A.15). Si el job no corre, la ventana se alarga (P17).
    - Cuando el estado del pedido admite la transición, se guarda en la misma transacción que el pago, con el pedido bloqueado (D.5 y D.7). Si falla, se deshace todo: el pago sigue en su estado anterior, el aviso responde un error y la pasarela reintenta, o el job o la conciliación lo resuelven en su siguiente pasada.
    - **Cuando el estado del pedido no admite transición** (`CANCELLED`, o ya pagado por otro intento), el pago se registra `PAID` igual, el pedido no cambia y se registran un error operativo y una alerta (A.21 y A.22).
    - Para que se cumpla, ningún camino escribe `PAID` sin pasar por la misma operación que decide el pedido: el aviso, el job, la conciliación y el cambio de opción usan un único punto de decisión.
    - **Si el invariante aparece roto** (por un error de código o un cambio manual en la base), el job no cancela ni libera. Verifica el cobro con Mercado Pago antes de reparar: si confirma la aprobación, completa la confirmación del pedido sin tocar el pago; si no la confirma, no cambia nada y lo deja para revisión manual (A.13).
    - Hoy no hay código del aviso. El invariante es de diseño y se demuestra con pruebas al implementar.

### E. Coordinación entre procesos

Las reglas D.6 a D.9 se aplican a todos. Lo que falta definir de cada proceso está en la última columna.

| Proceso | Qué modifica | Lo aprobado | Pendiente |
|---|---|---|---|
| Iniciar un pago (`reserve`) | Inserta un pago y cambia la retención del pedido | Bloquear el pedido primero (D.7) y, dentro de la transacción, revisar su estado, su retención y el tope de intentos (A.8 y A.9). Si hay un pago `PENDING` sin referencia con el plazo de gracia vencido, cerrarlo antes (D.3) | — |
| Crear el cobro | Nada en la base | Fuera de toda transacción (D.6) | — |
| `attachCheckout` | Referencia y URL del pago | Actualización condicional (D.8) | — |
| `markFailed` | Estado del pago | Actualización condicional (D.8); también ante una falta de respuesta al crear (D.3, P6); guarda el motivo (P5) | — |
| Aviso de Mercado Pago | Pago y pedido; nunca la franja (D.4). En Mercado Pago, solo la cancelación de A.21 | D.2; la regla central de D.4; D.5 a D.7; criterio común de D.10; A.21, con la cancelación después del commit; y A.22 | — |
| Job de vencimiento (PR 3) | Pago, pedido y franja | D.6, D.7 y D.9; C2 para `processing / in_process` y `processing / pending_review_manual`; A.13 a A.15; A.18 a A.20 | El módulo dueño (P12); qué pasa si no corre (P17); el mecanismo de las alertas (P11) |
| Conciliación | Pago y pedido; nunca la franja | D.6, D.7 y D.10; A.17 | El módulo dueño (como P12); el mecanismo de las alertas (P11) |
| Cambio de opción de pago (PR 2b, después del PR 2; hasta entonces, 409) | Pago y un pago nuevo | D.6 y D.7; cierre verificado del cobro anterior antes de crear el nuevo; reutiliza la consulta de D.4, el punto de decisión de D.10 y la cancelación de A.13 (P13, partes 1 y 2); cerrar el anterior y guardar el nuevo, en una sola transacción; el intento cerrado cuenta para el tope de A.9 (P13, partes 1 a 3) | — |

### F. Detalles de implementación (orientativos; se verifican al implementar)

**Cambios de datos previstos** (cada uno es una migración nueva; ninguna se ejecuta con este ADR):
- `PENDING_PAYMENT_NO_SLOT` en la restricción `ck_order_status` (creada en la migración V6).
- `REFUNDED` en la restricción `ck_payment_status` (creada en la migración V8).
- Un campo en `payment` para el último estado del proveedor (D.1). Nombre y forma, por definir al implementar. El ejemplo aprobado (`in_process`) es un **detalle**, no un estado: si el campo solo guardara el `status`, no lo conservaría.
- Un campo en el pedido con el **instante en que entró en `PENDING_PAYMENT_NO_SLOT`**. Se fija una sola vez, en esa transición y en la misma transacción, y no se reinicia. La alerta de 24 horas de A.17 se cuenta desde ahí.
- Un campo en el pago con el **motivo**, distinto del estado del proveedor (D.1): por qué sigue `PENDING` (C2, A.19, A.20) o por qué quedó `FAILED` (P5). Lo usan los mensajes de A.23 y la operación.
- El **instante de vencimiento del cobro** (creación más `expiration_time`), guardado o calculado, para A.18 y A.19.
- Se conserva la **URL del checkout**, que hoy ya guarda `attachCheckout`, para el botón "Volver a pagar" (A.23).
- Ajustes nuevos en la base: el margen de A.19 (15 minutos), la frecuencia de la conciliación (1 hora) y su alerta (24 horas).

*Recomendaciones sin aprobar:*
- Validar `payment.mercadopago.checkout-expiration` al arrancar, con un máximo (por ejemplo, no más que los minutos de la opción). A.19 supone un vencimiento corto; el valor de 24 horas usado en V1 era solo para la prueba.
- Registrar cada par de estado y detalle recibido de la pasarela y alertar ante uno no visto antes, para detectar si producción difiere del sandbox.

**El adaptador de la pasarela: consultar y cancelar** (paso 1 de la parte 2 del PR 2; decidido el 2026-11-21 y el 2026-11-22). Lo que lo respalda está en H, "Comprobaciones del 2026-11-21 y del 2026-11-22".
- **El puerto `PaymentGateway` suma dos operaciones:**
  - `queryStatus(referencia del cobro)`;
  - `cancelCheckout(CancelRequest)`, con la referencia del cobro, el código del pedido y el id del pago.

  Las dos usan un segundo cliente HTTP, con 3 s de conexión y 8 s de respuesta (D.4 y A.21). Crear el cobro sigue con 5 s y 15 s.

1. **Qué devuelve la consulta.**
   - Un `GatewayStatus` con cuatro datos: el resultado, el estado y el detalle originales del proveedor, y una marca de anomalía (A.22).
   - **Los resultados** son `APPROVED`, `EXPIRED`, `CANCELLED`, `REFUNDED`, `UNCHANGED` y `UNRECOGNIZED`. Son los cinco de D.4, con "cerrado" separado en sus dos variantes.
   - **`UNCHANGED` y `UNRECOGNIZED` no son intercambiables:** el segundo pide error operativo y alerta.
   - El vocabulario de Mercado Pago no sale del adaptador. A.18 y A.20 se resuelven ahí dentro.
   - **Los valores del proveedor** solo se aceptan con el formato `[a-z0-9_]{1,50}`. Las columnas de V10 tienen 50 caracteres.
     - Cualquier otro valor (ausente, vacío, más largo o con otros caracteres) da `UNRECOGNIZED`, que no guarda nada (D.4).
     - **Por qué el formato y no solo el largo:** un valor corto con un carácter nulo hace fallar el guardado en PostgreSQL. El único camino por el que llega a la base un texto que no controlamos es el detalle de A.20 (`failed` con cualquier detalle).
     - **Única excepción:** `created` sin detalle, o `created / created`, da `UNCHANGED`, y el detalle se guarda vacío. Mercado Pago no envía el detalle de una order recién creada (H, #1).
     - **`GatewayStatus` vuelve a comprobar el formato** en los resultados conocidos, y acepta un detalle vacío. Solo el adaptador decide cuándo es válido.
   - **El log:** con `UNRECOGNIZED`, el error operativo muestra el valor recibido.
     - Lo recorta a 200 caracteres, avisando del largo real.
     - Escapa todo lo que no sea ASCII imprimible: un salto de línea se ve como `\n`, y lo demás como `\uXXXX`.
     - Afecta solo al log: la clasificación usa el valor completo, y nada recortado se guarda.
   - **La marca de A.22 (`approvedTransactionsAnomaly`)** solo vale con `APPROVED`. Se enciende en cualquiera de estos casos:
     - las transacciones `processed` no son exactamente una;
     - la suma de sus `paid_amount` supera el `total_amount` de la order;
     - falta alguno de esos montos o no se puede leer.

     Se suma `paid_amount` y no `amount`, porque una transacción rechazada también trae `amount` (H, #17). El caso "ninguna aprobada" es un agregado a A.22. Con la marca encendida, el pago queda `PAID` igual, y se registran un error operativo y una alerta.
2. **Las respuestas anómalas de la consulta.**
   - Solo se traduce un 200, en JSON legible, con el mismo `id` que se pidió.
   - **Todo lo demás se trata como si no hubiera respondido:** 401, 403, 404, 429 y otros 4xx, un 200 que no es JSON, u otro `id`.
     - No cambia nada.
     - Se registra un error operativo con el HTTP, los códigos de error de Mercado Pago y la referencia del cobro. Nunca el cuerpo, y con el escape del punto 1.
     - El aviso responde 503 (D.4).
   - **Dentro de un 200 válido, nada lanza una excepción.** Un campo que falta o viene mal lo resuelven las reglas del punto 1.
   - **Por qué 503, incluso con un 404:**
     - un 404 puede ser un token de otra cuenta, y no se distingue de un cobro inexistente;
     - responder 200 perdería la aprobación tardía de un intento cerrado (A.21), que la conciliación no consulta.
   - **Costo aceptado:**
     - si el problema es permanente, Mercado Pago reenvía el aviso sin final y queda ruido en el log;
     - hasta que exista P11, nadie se entera solo.
   - **Para el job y la conciliación**, una respuesta anómala es "no respondió" (A.15).
3. **La llave de la cancelación:** es nueva en cada llamada, con el formato `cancel-{código del pedido}-{id del pago}-{UUID nuevo}` (A.13). Cada cancelación, salga bien o mal, deja una línea en el log con:
   - el pedido, el pago y el cobro;
   - quién la pidió: el aviso (A.21), el job o el cambio de opción;
   - la llave y el resultado.

   Sin datos personales.
4. **El vencimiento de A.18 (su condición 2):**
   - Se cumple si `created_date + expiration_time` es igual o anterior a la hora actual, según el reloj del servidor (el `Clock` inyectado).
   - Se comprueba en el adaptador, sin margen.
   - Si alguna de las dos falta o no se puede leer, el resultado es `UNRECOGNIZED`: no saber no es lo mismo que "no venció".
   - **Por qué sin margen:** Mercado Pago marca el vencimiento minutos después (H, #16). Si los relojes difirieran, el resultado sería A.20, que no cierra nada.
5. **Qué devuelve la cancelación:**
   - Un `CancelResult` con el resultado, la llave usada, el HTTP y los códigos de error.
   - **Los resultados:**
     - `CANCELLED`: un 200 con un cuerpo legible `canceled / canceled`;
     - `ALREADY_CLOSED`: 409 `order_already_canceled`, que llega tanto si se canceló antes como si venció;
     - `NOT_CANCELLABLE`: 409 `cannot_cancel_order`;
     - `UNCONFIRMED`: todo lo demás.
   - **Solo `CANCELLED` confirma.** Con lo demás, el job y el cambio de opción vuelven a consultar (A.13, P13), y el aviso solo lo registra (A.21).
   - No lanza excepciones por culpa de la pasarela.
   - El adaptador arma y devuelve la llave. La línea de log la escribe la aplicación, porque es la que sabe quién pidió la cancelación.
- **Para el PR 3:** el job necesita saber qué tipo de "sin cambio" es (C2, A.19, A.20 o `created`) y, en A.19, las transacciones. El PR 3 amplía el resultado de la consulta con eso, sin vocabulario de Mercado Pago. El job nunca decide leyendo el estado del proveedor.
- **Por comprobar:** `refunded / refunded` no se ha visto en el sandbox. Si Mercado Pago usa otro detalle, el resultado es `UNRECOGNIZED` con alerta, que es seguro.
- **Precisiones al programar y revisar el paso 1** (aprobadas el 2026-11-22; código en `064b4a4`). Todas van hacia el lado seguro:
  - **La respuesta se lee como árbol JSON**, no con clases fijas, para que un campo de otro tipo dentro de un 200 válido no lance una excepción (punto 2).
  - **Las transacciones:** una lista `transactions.payments` vacía significa "no hay ninguna". Si falta o tiene otra forma, no se puede leer: con `failed / expired` el resultado es `UNRECOGNIZED`, y con `processed / accredited` se enciende la marca de A.22.
  - **Los montos de A.22** se aceptan en texto (`"98000"`, `"98000.00"`) o como número, con hasta 15 dígitos enteros y 4 decimales. Un monto negativo, más largo o de otro tipo es ilegible y enciende la marca.
    - Por qué el tope: sin él, un valor como `1e99999999` se lee sin problema, pero sumarlo obliga a escribir millones de dígitos, y la consulta no terminaba (comprobado el 2026-11-22).
  - **El vencimiento de A.18 (punto 4):** una duración cero o negativa (`PT0S`, `PT-1M`), o en meses (`P1M`), es ilegible y da `UNRECOGNIZED`.
  - **Quién escribe en el log:**
    - con `UNRECOGNIZED` o con la marca de A.22, el adaptador escribe un aviso con la referencia, la razón y los valores recortados y escapados;
    - el error operativo con el pedido y el pago lo escribe quien consulta.
  - **Ningún error lleva el cuerpo de la respuesta,** ni en su mensaje ni en sus causas. Los códigos de error van escapados.
    - "No respondió" muestra la causa de red (por ejemplo, un tiempo agotado o una conexión rechazada) solo si es una excepción de red del propio Java: un error al leer el JSON puede citar un trozo del cuerpo.
    - Lo mismo vale desde ahora para crear el cobro. Antes, un 5xx dejaba el cuerpo completo en el log y los códigos sin escapar (corregido el 2026-11-22).
  - **La cancelación:**
    - un 200 solo confirma si además trae el mismo `id`;
    - un 409 da `ALREADY_CLOSED` o `NOT_CANCELLABLE` solo si hay al menos un código de error y todos son ese (la misma regla que al crear, P5).
  - **La llave de la cancelación:** el código del pedido solo acepta letras, números y guiones (hasta 64), y el id del pago tiene que ser positivo. Así ningún carácter rompe el encabezado HTTP, y la llave más larga posible mide 128, el máximo de Mercado Pago.
  - **Comprobado con pruebas:**
    - el tiempo máximo cubre también un cuerpo que llega gota a gota;
    - las redirecciones no se siguen, y cuentan como "no respondió", para que el token no viaje a otra dirección;
    - la referencia del cobro se codifica en la ruta: una `/` o un `?` no la llevan a otra ruta de la API.

**El pedido ante un pago resuelto** (paso 2 de la parte 2 del PR 2; aprobado el 2026-11-22; código en `ca8054d`):
- **El criterio común de D.10 vive en pedidos** (`OrderPaymentOutcomeService`), junto a los datos del pedido. El aviso, el job y la conciliación lo usan igual. **Siempre devuelve lo que decidió;** nunca cambia nada en silencio.
- **Se llama con el pedido ya bloqueado,** dentro de la transacción en la que se guarda el pago (D.5 y D.7).
- **Al aprobarse un pago** (`applyApproval`):

  | El pedido está… | Resultado | Qué cambia |
  |---|---|---|
  | `PENDING_PAYMENT` sin la marca | `CONFIRMED` | Pasa a `CONFIRMED` y conserva la franja, aunque la retención haya vencido (P15) |
  | `PENDING_PAYMENT_NO_SLOT` | `PAID_WITHOUT_SLOT` | Pasa a `PAID_WITHOUT_SLOT` (A.3) |
  | `CONFIRMED` o `PAID_WITHOUT_SLOT` | `ALREADY_PAID` | Nada. Posible cobro doble (A.22) |
  | `CANCELLED` | `ORDER_CANCELLED` | Nada. Se cobró un pedido cancelado (A.21) |
  | `PENDING_PAYMENT` con la marca anotada | `SLOT_INCONSISTENT` | Nada. Quien llama no guarda el pago, deshace todo y responde con un error (D.10) |

- **Al cerrarse un intento sin aprobación** (`applyClosure`): con el pedido `PENDING_PAYMENT_NO_SLOT` da `CANCELLED` (A.16); con cualquier otro estado da `UNCHANGED`.
  - Con un pedido `PENDING_PAYMENT` que tiene la marca anotada, también da `UNCHANGED`: lo detecta el job antes de liberar (D.10).
  - Se consideró un resultado propio para ese caso, y no se adoptó (2026-11-22).
- **Cómo se guarda:**
  - con actualizaciones condicionales en JPQL (D.8), que exigen la transacción de quien llama;
  - solo cambia el estado: `no_slot_since`, la retención y los cupos de la franja no se tocan;
  - si el cambio no toca ninguna fila, se lanza `OrderStatusConflictException` y se deshace toda la transacción, incluido el pago.
- **Dónde se hace cumplir la máquina de estados (sección C):** en el servicio, con `OrderStatus.canTransitionTo`. La base solo exige que un pedido `PENDING_PAYMENT_NO_SLOT` tenga la marca. Todo cambio de estado tiene que pasar por el servicio.
- **No se inicia un pago en un pedido inconsistente** (A.9 y D.10; aprobado el 2026-11-22). Si el pedido está `PENDING_PAYMENT` con la marca anotada:
  - `reserve` lo rechaza antes de todo, incluso antes de devolver un enlace ya creado;
  - el cliente recibe el mismo 409 que con un pedido que no se puede pagar;
  - queda un error operativo en el log, con el código del pedido y sin datos personales.

  **Límites aceptados:**
  - un enlace de pago que el cliente ya tenía abierto sigue sirviendo en Mercado Pago; si lo paga, la aprobación da `SLOT_INCONSISTENT` y lo revisa una persona;
  - el cliente ve "pendiente de pago" en su pedido, pero no puede pagarlo.

  Los dos solo aparecen por un error de código o un cambio manual en la base. Se consideraron cancelar ese enlace (cubre solo una parte de los casos) y un mensaje propio para el cliente, y no se adoptaron.
- **Para el paso 3:** la capa de aplicación no puede escribir en el log (`ArchitectureTest`, regla 2). Los errores operativos del aviso (D.10, A.14, A.21 y A.22) necesitan una vía propia, que se decide en el plan del paso 3, ligada a P11. Además, el pago se actualiza también con JPQL condicional, porque cada cambio del pedido hace que la transacción vuelva a leer de la base lo que tenía en memoria. *(Decidido en el plan del paso 3, abajo. Hecho: las actualizaciones del pago en la tanda 2, `199541c`, y la vía de los errores operativos en la tanda 3, `3ddeeca`.)*

**El paso 3: procesar el aviso** (parte 2 del PR 2; plan aprobado el 2026-11-22):
- **Cómo se reparte:**
  - **Un coordinador, sin transacción** (`payment/application/service`). Recibe la pasarela y la referencia del cobro y devuelve qué pasó: procesado, referencia desconocida o reintentar. No sabe de HTTP; lo reusan después la conciliación y el job (D.4, requisito de separación). Busca el pago por su referencia, consulta a la pasarela, abre la transacción corta y, después del commit, pide la cancelación de A.21 y escribe los errores operativos.
  - **Una transacción corta**, con su envoltorio `@Transactional` en `infra/config` (como `TransactionalPaymentAttemptService`). Bloquea el pedido y después el pago, aplica la tabla de D.4 con `OrderPaymentOutcomeService` y devuelve qué decidió y si hay otro intento abierto por cancelar.
  - **Los errores operativos se escriben fuera de la transacción**: después del commit, o después de deshacerla. Así un rollback no los borra, y una futura bandeja de salida (P11) no los perdería.
- **Las cinco tandas:** 1, los bloqueos con espera máxima y los tiempos en la configuración (hecha, ver abajo); 2, las actualizaciones condicionales del pago (a `PAID`, a `EXPIRED` o `CANCELLED`, a `REFUNDED`, y solo el estado del proveedor), que nunca aceptan un resultado `UNRECOGNIZED` (hecha, ver abajo); 3, la vía de los errores operativos (hecha, ver abajo); 4, la transacción con la tabla de D.4 (hecha, ver abajo); 5, el coordinador con la cancelación de A.21 (hecha, ver abajo).
- **Los errores operativos (decisión 1, opción A):** un puerto de salida, `PaymentIncidents`, en `payment/application/port/out`, con un método por caso (D.10, A.21, A.22, A.14 y P14, el reembolso de un pago pendiente, cada cancelación y la cancelación imposible). Un adaptador en `infra` los escribe en el log con SLF4J y escapa los valores externos (reusa `LogSafe`, que pasa a un paquete de infra compartido de pagos). Cuando llegue P11, otro adaptador manda la alerta sin cambiar la lógica. Solo lleva el código del pedido, ids y referencias, sin datos personales. Evitar alertas repetidas queda para P11.
  - Se descartaron devolver los incidentes y que cada llamador los escriba (si uno se olvida, nadie lo nota) y abrir la regla 2 de `ArchitectureTest` a SLF4J (rompe una regla de arquitectura y no deja dónde enchufar P11).
- **El tiempo agotado de un bloqueo** llega a la aplicación como una excepción propia (`OrderLockTimeoutException` o `PaymentLockTimeoutException`), no como una de Spring, que la aplicación no puede ver; el coordinador responde "reintentar". La falta de conexión ocurre antes de entrar a la transacción y la traduce a 503 la recepción (paso 4).
- **La tanda 1, hecha el 2026-11-22:**
  - `OrderLockService.lockById(id, espera)` y `PaymentRepositoryPort.findByIdForUpdate(id, espera)`: el candado por id con espera máxima (D.4; detalle en "Lo que se comprobó al programarlo", en D.4).
  - **Los dos vuelven a leer la fila después de bloquearla (`refresh`), aprobado el 2026-11-22.** Una prueba mostró el riesgo que describe "Cuidado con Hibernate" (abajo): si el pago se había leído antes en la misma transacción y otro proceso lo cambió a `EXPIRED`, el bloqueo devolvía `PENDING`. Las actualizaciones condicionales (D.8) impedían escribir encima, pero el aviso terminaba en 503 y en un reenvío de unos 15 minutos, tiempo en el que el job puede liberar la franja y el pedido terminar en `PAID_WITHOUT_SLOT`. Leer de nuevo cuesta una consulta corta por bloqueo. Se descartaron solo documentar la regla (depende de que cada código nuevo la respete y esté probado), fallar si la fila ya se había leído (necesita una parte interna de Hibernate y también termina en reintento) y vaciar la memoria de la transacción (afecta otras filas que quien llama puede estar usando).
  - **El tiempo agotado se reconoce aunque la fila ya se hubiera leído (2026-11-22).** Al volver a revisar la tanda 1, una prueba mostró que en ese caso Hibernate envuelve el error con una capa más, y salía una excepción de Spring en vez de la propia: el refuerzo de arriba arreglaba el estado devuelto, pero el error seguía dependiendo del orden de lectura. Se busca el tiempo agotado en toda la cadena de causas, en el helper `LockTimeouts` de `shared` (ADR 0010), que también tiene la pista y la revisión de "de 1 ms en adelante". Se descartaron buscar el código `55P03` de PostgreSQL (repite lo que ya hace Hibernate), revisar solo las dos formas vistas (se rompe si Hibernate agrega otra capa), traducir el error de Spring más arriba (queda lejos del bloqueo y cada uso lo repetiría), sacar la fila de la memoria antes de bloquear y cambiar a una consulta con bloqueo (habría que volver a comprobarlo todo).
  - Los cuatro tiempos de Mercado Pago, el del bloqueo y el de la conexión, en la configuración (D.4).
- **La tanda 2, hecha el 2026-11-22:** cuatro operaciones en `PaymentRepositoryPort`, cada una con una actualización condicional (D.8) que devuelve `false` y no toca nada si el pago ya no está como se esperaba. Todas guardan el estado y el detalle del proveedor (D.1), y exigen una transacción abierta.
  - `markPaidIf`: a `PAID` desde `PENDING`, o desde un intento cerrado (A.21). La sentencia exige referencia, así que un `FAILED` sin referencia nunca pasa a `PAID`. Borra el motivo, que solo explica un `FAILED`.
  - `closeIfPending`: `PENDING` → `EXPIRED` o `CANCELLED`. El estado sale del resultado de la pasarela, no lo elige quien llama.
  - `markRefundedIfPaid`: `PAID` → `REFUNDED` (A.4). `resolved_at` no cambia: el reembolso no resuelve el intento, y su fecha queda para P9.
  - `recordProviderStatusIfPending`: el pago sigue `PENDING` y solo se guarda el estado del proveedor, tal cual llega (si llega sin detalle, el detalle anterior no se queda).
  - **Cada una acepta solo su resultado** (aprobado, cerrado, reembolsado o sin cambio). Con `UNRECOGNIZED`, o con uno que no le corresponde, lanza un error antes de tocar la base. Es la segunda barrera: la primera es que el aviso no abre la transacción con un resultado no reconocido.
  - **`resolved_at` en A.21 (decisión del 2026-11-22, opción A):** cuando un intento cerrado pasa a `PAID`, `resolved_at` pasa a la hora de la aprobación y reemplaza la del cierre. Sirve para medir cuánto tarda cada medio (ADR 0013, punto 5), y un pago `PAID` no debe decir que se resolvió antes de pagarse. Se descartó conservar la hora del cierre. **Precisión del 2026-11-22 (tanda 4, opción A):** "la hora de la aprobación" es la hora en que nuestro sistema procesa la aprobación, porque lo que devuelve la consulta a la pasarela no trae ninguna hora. Solo se aleja de la real cuando hay reintentos (por ejemplo, 15 minutos si el primer aviso falló). Es lo mismo que ya hacen el cierre por falla y el del intento a medio crear. Se descartó pedirle la hora a Mercado Pago: había que agregarla al resultado de la consulta, y no se comprobó qué campo la trae ni si siempre viene. La hora real se busca en Mercado Pago con la referencia del cobro (pendiente 65). *(Corrección del 2026-11-22: aquí decía que la hora del cierre quedaba en el error operativo de A.21. Era falso: A.21 solo registra un error operativo si el pedido ya estaba cancelado o era un pago duplicado. Ahora cada aprobación tardía deja una línea de aviso con el estado anterior, sin la hora (tanda 3). La hora del cierre no queda en nuestro sistema; Mercado Pago guarda las fechas de la order, que se buscan con la referencia del cobro. Guardarla queda como posible mejora, pendiente 65.)*
  - **Revisión del 2026-11-22 (rompiendo el código a propósito):** el código estaba bien, pero dos pruebas eran permisivas. Quitar el id de las sentencias, con lo que se cambiarían todos los pagos de la tienda en ese estado, solo lo detectaba la prueba de cerrar; ahora cada operación tiene una prueba con un pago vecino que debe quedar intacto. Escribir primero y rechazar después no lo detectaba ninguna, porque deshacer la transacción borra lo escrito; ahora la fila se lee dentro de la misma transacción, antes de deshacerla. Además, a quien llama el rechazo le llega envuelto por Spring (`InvalidDataAccessApiUsageException`) y deja la transacción marcada para deshacerse; y que el pedido y el pago ya estén bloqueados no lo comprueba el adaptador: es obligación de la tanda 4.
  - **Contradicción conocida:** el comentario de la migración V10 dice que un estado desconocido del proveedor "se guarda igual para poder alertar". Lo que vale es D.4: un resultado no reconocido nunca se guarda. La migración no se edita, porque Flyway compara su contenido.
  - **Para la tanda 4:** estas sentencias vacían la memoria de Hibernate de la transacción (`clearAutomatically`), igual que las de pedidos. Lo que se leyó antes queda desconectado: después de un cambio hay que volver a leer (los bloqueos por id ya lo hacen).
- **La tanda 3, hecha el 2026-11-22:** el puerto `PaymentIncidents` (`payment/application/port/out`) y su adaptador `LogPaymentIncidents` (`payment/infra/adapter/out/log`), que escribe en el log.
  - **Un método por caso:** el pedido inconsistente (D.10), un pago aprobado con el pedido cancelado (A.21), otro pago aprobado en un pedido ya pagado y la marca de varias transacciones (A.22), un resultado inesperado (A.14, P14, el reembolso de un pago pendiente y un pago `PAID` que la pasarela da por cerrado), la aprobación tardía (A.21), cada cancelación del otro intento y el intento que no se puede cancelar.
  - **Cómo se distinguen en el log:** `Error operativo [alerta]:` los que piden alerta (P11 los mandará por otra vía), `Error operativo:` los que solo piden revisión. La aprobación tardía es un aviso (`WARN`). Una cancelación que salió bien, o que encontró el cobro ya cerrado, es informativa; si no se confirmó, es error operativo.
  - **La aprobación tardía (decisión del 2026-11-22):** cada vez que un intento cerrado se aprueba después, queda una línea con el pago, el pedido, el cobro, **el estado anterior** y lo que pasó con el pedido. Sin la hora del cierre: Mercado Pago guarda las fechas de la order, y se buscan con la referencia del cobro. Guardarla en nuestro sistema queda como posible mejora (pendiente 65). Se descartaron anotar también la hora (el pago, tal como lo lee el código, no la trae: había que cambiar el modelo, unos 18 lugares) y no anotar nada.
  - **Nunca lanza:** se llama después de guardar, y un dato que falta se ve como "(sin valor)". Solo lleva el código del pedido, ids y referencias, sin datos personales. Las referencias y los valores de la pasarela pasan por `LogSafe`, que se movió a `payment/infra/log` para que lo usen la pasarela y este adaptador.
  - **Revisión del 2026-11-22:** las pruebas solo buscaban cada dato en cualquier parte de la línea, así que intercambiar el pago y el pedido no fallaba; ahora buscan cada dato junto a su etiqueta ("pago 123", "pedido …", "cobro …"). Dos textos suponían que siempre llama el aviso ("la pasarela reintentará", "pedida por: aviso"); el mismo procesamiento lo usará la conciliación (D.4), así que ahora dicen "se reintentará" y "pedida por: A.21, al aprobarse otro intento". Se comprobó que Spring registra un solo `PaymentIncidents` y que los códigos de error de la cancelación ya llegan escapados.
  - **El error del inicio de pago (D.10, `PaymentExceptionHandler`) sigue escribiéndose en el manejador web:** no pasa por este puerto. Se puede unificar después.
- **La tanda 4, hecha el 2026-11-22:** `PaymentResolutionService` (`payment/application/service`, Java puro), su envoltorio `TransactionalPaymentResolutionService` (`infra/config`, una transacción corta) y el resultado `PaymentResolution`.
  - **Qué recibe:** el id del pago y el de su pedido (los que encontró el coordinador con la referencia del cobro) y lo que respondió la pasarela. Un resultado `UNRECOGNIZED` falla antes de bloquear nada: es una barrera más, entre la del coordinador (que no abre la transacción con él) y la de las operaciones de la tanda 2.
  - **Qué hace:** bloquea el pedido y después el pago (D.7), cada uno con la espera de `payment.resolution.lock-timeout`; comprueba que el pago sea de ese pedido; y aplica la tabla de D.4 con `OrderPaymentOutcomeService` y las cuatro operaciones de la tanda 2. Con los dos bloqueos puestos, una operación condicional que no cambia ninguna fila es un error: se lanza y se deshace todo.
  - **D.10 sin nada que deshacer:** en una aprobación, primero se le pregunta al pedido. Si está inconsistente no cambia, tampoco se guarda el pago (ni el estado del proveedor) y el resultado pide reintentar. No hace falta lanzar una excepción para deshacer, porque no se escribió nada.
  - **Qué devuelve (`PaymentResolution`):** el código público del pedido (sacado del pedido bloqueado: los errores operativos no llevan ids internos de pedidos), el pago, su referencia, el estado antes y después, lo que pasó con el pedido, si la respuesta era inesperada, y el otro intento que sigue `PENDING` después de una aprobación (A.21), con o sin referencia.
    - `changed()`: si el pago cambió de estado; los efectos hacia afuera solo salen si es verdadero (D.4, paso 6). Guardar solo el estado del proveedor no cuenta.
    - `retryLater()`: si hay que reintentar por D.10.
    - `reportTo(PaymentIncidents)`: escribe los errores operativos y avisos que dejó la decisión, en un solo lugar junto a ella. Lo llama el coordinador después del commit (tanda 5), que también escribe las líneas de la cancelación del otro intento.
  - **`resolved_at`:** la hora en que se procesa (ver la precisión de la tanda 2).
  - **El otro intento abierto (decisión del 2026-11-23, opción B):** se devuelve después de cualquier aprobación, sea cual sea el estado del pedido, para que el coordinador pida cancelarlo (ver la precisión de A.21).
  - **Pruebas:** `PaymentResolutionIntegrationTest` (54, PostgreSQL real, con la espera bajada a 2 s): cada fila de la tabla, con lo que queda en el pago y en el pedido y los errores operativos que se escribirían; un resultado no reconocido que no espera un pedido bloqueado; un pago de otro pedido; los dos tiempos agotados sin cambios; "otro proceso cambia el pago mientras el aviso espera el pedido" (el job lo cierra y el aviso lo trata como aprobación tardía); y dos avisos a la vez del mismo pago, con un solo cambio.
  - **Revisión del 2026-11-23 (rompiendo el código a propósito):** de 17 cambios malos, las pruebas detectaron 16. El que no: quitar la protección que deshace todo cuando un cambio del pago no se aplica con los bloqueos puestos. Se puede provocar con un pago `PENDING` sin referencia que llega aprobado: sin la protección quedaba el pedido `CONFIRMED` con el pago `PENDING`. Ahora hay una prueba, y el mensaje del error dice las dos causas posibles. Además: "dos avisos a la vez" ahora obliga a que los dos esperen el bloqueo al mismo tiempo (antes pasaba aunque fueran uno detrás del otro; una sonda la corrió 20 veces seguidas y pasó todas, en unos 1,25 s de los 2 s de límite); se prueba la aprobación tardía en cada estado del pedido de la tabla de A.21, con el otro intento devuelto en todos (opción B); y dos esperas de las pruebas bajaron de 4 s a 3 s. Con los arreglos, las pruebas detectan los 17 y dos más (devolver el otro intento solo si el pedido queda pagado ahora, y leer el pedido sin bloqueo). Esa prueba sola no detecta que falte el bloqueo del pedido: dos avisos del mismo pago ya los ordena el bloqueo del pago. El del pedido lo vigilan otras dos pruebas (el tiempo agotado y "otro proceso cambia el pago mientras el aviso espera el pedido"). En la segunda revisión se completaron las 12 combinaciones de un intento cerrado con un resultado que no es aprobado. Se revisó que la opción B no cambia nada del código anterior: solo la usa la transacción de la tanda 4, y un aviso repetido de un pago ya `PAID` sigue sin devolver otro intento.
- **La tanda 5, hecha el 2026-11-23:** el coordinador `ResolvePaymentService` (`payment/application/service`, Java puro, sin transacción propia) y su bean en `PaymentBeanConfig`.
  - **Qué hace:** `process(pasarela, referencia del cobro)` devuelve `PROCESSED`, `UNKNOWN_REFERENCE` o `RETRY_LATER` (el aviso responderá 200, 200 y 503 en el paso 4).
    1. Busca el pago por la pareja pasarela y referencia, sin candado (`PaymentRepositoryPort.findByProviderReference`, nueva; usa la restricción única de V8). Si no existe, no consulta a la pasarela ni crea nada (D.4, paso 2).
    2. Consulta a la pasarela fuera de toda transacción. Si no responde, o responde algo anómalo, no cambia nada y pide reintentar.
    3. Un resultado no reconocido no abre la transacción: escribe un error operativo solo si nuestro pago está `PENDING` o `PAID` (según la lectura sin candado, que solo decide si se escribe) y responde procesado.
    4. Con cualquier otro resultado, llama a la transacción de la tanda 4.
    5. Después del commit: la línea del cambio de estado, si lo hubo; los errores operativos de la decisión (`reportTo`); y la cancelación del otro intento abierto (A.21), que no cambia la respuesta.
  - **Decisiones del 2026-11-23, una por una:**
    1. **El código público del pedido en el error de "no reconocido"** (opción A): pedidos suma `OrderQueryService.getById`, con `OrderRepositoryPort.findById`, una lectura sin candado. Hacía falta porque ese caso no abre la transacción, que es la que saca el código del pedido bloqueado. Se descartaron escribir el error sin el código del pedido y que la búsqueda del pago uniera la tabla de pedidos (pagos leería por dentro una tabla de otro módulo).
    2. **La línea de la referencia desconocida** (opción A): la pide el coordinador por el puerto (`unknownReference`, informativa) y la escribe `LogPaymentIncidents`, con la referencia y la pasarela escapadas. Se descartó que la escribiera la recepción (paso 4): se probaría recién allí y dependería de que nadie se olvide de escribirla.
    3. **Las fallas de la transacción** (opción A): se atrapa solo una lista conocida, y las dos salidas piden reintentar.
       - Un bloqueo agotado (`OrderLockTimeoutException` o `PaymentLockTimeoutException`) deja un aviso, `resolutionBusy`. Cuenta cuántas veces pasa (pendiente 56).
       - `IllegalStateException`, `OrderStatusConflictException` u `OrderNotFoundException` dejan un error operativo, `resolutionFailed`, con el tipo del error y no con su mensaje, que puede llevar el id interno del pedido.
       - Lo demás (la base sin conexión, que llega como un error de Spring que la aplicación no puede ver, o un error de programación) sigue hasta la recepción, que responde y lo escribe completo.
       - Se descartó atrapar todo: mezclaría lo que es normal con los errores de programación.
       - Se volvió a revisar por qué se acepta rendirse a los 5 s: los bloqueos son de un solo pedido o pago y duran milésimas, así que mucho tráfico en pedidos distintos no los cruza; el reenvío vuelve a consultar el estado (D.2); y antes de liberar una franja el job consulta el pago (A.13). El costo es un retraso de unos 15 minutos en confirmar, no una pérdida. Si pasa seguido en producción, la solución de fondo es "responder primero y procesar después" (pendiente 32).
    4. **La consulta que falla** (opción A): el adaptador de la pasarela arma el texto seguro (el HTTP, los códigos y la referencia escapados, nunca el cuerpo) y lo pone en la excepción; el coordinador lo pasa al puerto (`gatewayQueryFailed`) y `LogPaymentIncidents` lo escribe como error operativo. Antes, ese texto se perdía: el adaptador no escribe en el log. No se vuelve a pasar por `LogSafe` (duplicaría las barras y escaparía las tildes); solo se cortan los saltos de línea. Se descartó que lo escribiera el adaptador: no sabe el id del pago, y cada pasarela futura tendría que acordarse.
    5. **D.4, paso 6** (opción A): cada cambio de estado del pago deja una línea informativa, `paymentStatusChanged` ("Pago resuelto: …"), solo si el pago cambió en esta transacción, y antes de las demás. Dice qué pasó con el pedido. Es el punto donde se enchufará P11 para avisar al cliente y a la florista. Un aviso repetido no la repite, porque ya no cambia nada. Se descartó dejarlo para P11, que contradecía el paso 6.
  - **El otro intento lleva su pasarela** (`OtherAttempt.provider`): se cancela en la suya, que puede no ser la del pago aprobado (ADR 0014: varias pasarelas a la vez).
  - **Una cancelación que falla nunca deshace nada:** cualquier falla al pedirla, incluso una que no debería pasar (la pasarela ya no está disponible), deja la línea sin resultado y la respuesta sigue siendo procesado (A.21).
  - **Pruebas:**
    - `ResolvePaymentIntegrationTest` (27, PostgreSQL real, sin HTTP): una pasarela simulada, registrada junto a Mercado Pago (Mercado Pago con WireMock ya lo prueba su adaptador), y los errores operativos anotados por `RecordingPaymentIncidents`, que ahora comparte con la prueba de la tanda 4. Cubre la referencia desconocida sin consultar, la misma referencia de otra pasarela, la pasarela que no responde, el no reconocido sin esperar bloqueos y con cada estado, un pago cuyo pedido no existe, los dos bloqueos agotados, D.10 sin cancelación, la cancelación después del commit, las cancelaciones que no se confirman o que lanzan, el otro intento sin referencia, un reintento que no vuelve a cancelar, el pedido cancelado (opción B), la línea de cada cambio de estado (también cierre y reembolso; "sin cambio" no la escribe) y dos avisos a la vez con una sola cancelación.
    - **Cómo se prueba el orden de la cancelación:** cuando la pasarela simulada recibe el pedido de cancelar, lee la base desde otra conexión. Tiene que ver ya el pago `PAID` y el pedido `CONFIRMED`; si se cancelara antes del commit, vería el estado anterior.
    - `ResolvePaymentServiceTest` (5, con la transacción simulada): las fallas que no se pueden provocar desde afuera, porque con los dos bloqueos puestos un cambio que no se aplica es un error de código.
    - `LogPaymentIncidentsTest` pasa a 30.
  - **Revisión del 2026-11-23 (rompiendo el código a propósito):** las pruebas detectaron los 30 cambios malos. No atrapar `IllegalStateException` solo lo detecta la prueba con la transacción simulada. Sin cambios: si la pasarela de un pago queda sin credenciales, ese error llega hasta la recepción (es un error de configuración); y un no reconocido lee también las líneas del pedido para sacar su código (una consulta de más en un caso raro). La suite queda en 843 pruebas.

**El paso 4: recibir el aviso** (parte 2 del PR 2; siete decisiones del 2026-11-24, una por una, y un repaso de las siete antes de programar):
- **Cómo se reparte (decisión 1, opción C2):**
  - **Una recepción común**, `POST /api/v1/payment-notifications/{pasarela}`, en `payment/infra/adapter/in/web` (tanda 2). Busca el verificador de la pasarela por el nombre de la ruta (si no hay, 404), y solo si la firma pasa llama al coordinador de la tanda 5 con "pasarela + referencia". La capa de aplicación no cambia.
  - **Un verificador por pasarela**, con la interfaz `NotificationVerifier` en `in/web` y el de Mercado Pago en su propio paquete de entrada, `in/mercadopago`. Lee la clave de `MercadoPagoProperties`. Así lo de Mercado Pago queda en dos paquetes con su nombre (`in/mercadopago` y `out/mercadopago`), y ninguno depende del otro en la dirección equivocada.
  - **Se descartaron:** A, un controlador por pasarela (cada pasarela nueva repetiría la puerta); B, el `parseWebhook(RawWebhook)` del bosquejo del ADR 0003 en el puerto (la capa de aplicación vería encabezados y parámetros HTTP, y el adaptador de salida haría trabajo de entrada); C, el verificador en `out/mercadopago` implementando una interfaz de `in/web` (el paquete de salida dependería del de entrada); y C1, juntar todo Mercado Pago en `infra/adapter/mercadopago` (mueve clases ya hechas y cambia una regla de ArchUnit, para ganar solo una carpeta).
- **Qué se firma y qué id se usa (decisión 2, opción A'):** solo el `data.id` de la dirección; el cuerpo no se lee, porque Mercado Pago no lo firma. Lo firmado se arma con las partes que vinieron, como documenta Mercado Pago: si falta el `x-request-id` (o el id), se quita (no visto en el sandbox). Se exige `x-signature` con `ts` y `v1`.
  - **El id va en minúsculas solo para la firma, con `Locale.ROOT`** (con el idioma del servidor, en turco la I sería una i sin punto), y **al coordinador le llega tal cual.** La referencia se guarda como la devuelve Mercado Pago al crear el cobro, en mayúsculas, y la búsqueda del pago y la comparación del adaptador distinguen mayúsculas: en minúsculas el pago no se encontraría y se perdería en silencio como "referencia desconocida" (200), sin job ni conciliación que hoy lo rescaten.
  - Un `data.id`, un `x-signature` o un `x-request-id` repetidos se rechazan; un valor vacío cuenta como que no vino.
  - Se descartaron: la versión estricta (exigir el `x-request-id`: contradice la regla documentada y rechazaría avisos reales), tomar el id del cuerpo si falta en la dirección, y exigir que los dos coincidan.
- **El tema no se filtra (decisión 3, opción B):** todo aviso bien firmado con id va al coordinador. El `type` de la dirección no va firmado, y su nombre ya fue dudoso (V3): si se filtrara por `type=order` y Mercado Pago lo cambiara, todos los avisos reales se ignorarían con un 200. Un id de otro tema termina como referencia desconocida (200 y una línea, sin consultar a la pasarela). Costo aceptado: las simulaciones del panel suman líneas de referencia desconocida (pendiente 68). Un aviso bien firmado sin id → 200 y un aviso en el log. Se descartaron filtrar por tema, con o sin una línea de advertencia.
- **La firma rechazada en el log (decisión 4, opción B):** la escribe `LogPaymentIncidents`, por un método nuevo de `PaymentIncidents` (`notificationRejected`), que es donde se enchufará la alerta de "muchas seguidas" (P11). Es un aviso (WARN) con un motivo de una lista cerrada (`NotificationRejection`: sin clave, falta la firma, formato inválido, referencia repetida, no coincide), la pasarela y la referencia escapadas, la hora firmada solo si son dígitos, y si vino el `x-request-id`: lo que permite distinguir un aviso falso de una clave mal configurada. Nunca la clave, las firmas, los encabezados, el cuerpo ni la IP (la guarda Nginx). Lo raro (una puerta de entrada que usa un puerto de salida) queda explicado en el puerto. Se descartó que la recepción escribiera directo con SLF4J (quedaría lejos de las demás líneas y habría que moverla para P11). El límite de peticiones a la ruta queda en el pendiente 69.
- **Los errores internos (decisión 5, opción A ajustada; tanda 2):** lo que falla por dentro (la base sin conexión, un error de programación) → 503 sin cuerpo y una línea ERROR con el error completo, que escribe directo el manejador de errores del aviso (es un error técnico, como los del manejador global, y no una línea de negocio). Los errores de quien llama (las excepciones de Spring con su 4xx) conservan su 4xx: si no, darían un 503 que miente y llenarían el log de errores. `PaymentExceptionHandler` pasa a cubrir solo `PaymentController`: hoy cubre todo el paquete `in/web` con la máxima prioridad y se cruzaría con el de los avisos. Todas las respuestas del aviso, sin cuerpo. Salvo un error de programación del propio verificador, llegar al 503 exige pasar antes la firma: un aviso falso no puede llenar el log de errores. Se descartaron 503 para la base y 500 para lo demás (para la pasarela es igual) y dejar el 500 del manejador global (contradice D.4).
- **Las pruebas (decisión 6, opción A, con cuatro correcciones del repaso):**
  1. **El verificador solo, sin Spring, con firmas fijas calculadas fuera de Java** (con Python, una vez, usando la misma fórmula que dio "firma válida" contra los avisos reales del sandbox; clave, ids y request-id inventados). Si las firmas se calcularan con el mismo código que se prueba, un error compartido, como olvidar las minúsculas, pasaría la prueba. Incluye la prueba al revés: una firma hecha con el id en mayúsculas no pasa.
  2. **La ruta completa por HTTP** (tanda 2), con PostgreSQL real y WireMock, y un id con letras guardado en mayúsculas. Ahí las firmas pueden salir de un ayudante en Java: ese nivel prueba el recorrido, y la fórmula ya la vigila el primero.
  3. **El controlador con el coordinador simulado** (tanda 2), solo para lo que no se puede provocar desde afuera (la base caída, un error de programación, un error de quien llama). Es una excepción a "simular solo la pasarela", como en la tanda 5.
- **El token y la clave: las dos o ninguna (decisión 7, cambiada en el repaso):** con las dos, normal; sin ninguna, la aplicación arranca sin ofrecer Mercado Pago (las pruebas, el CI y Docker, que no pasan ninguna); **con solo una, no arranca**, y el mensaje nombra la variable que falta sin mostrar ningún valor. Primero se había aprobado "sin clave, Mercado Pago no se ofrece y se escribe un error al arrancar". En el repaso salió que esa forma bloqueaba también la consulta y la cancelación de cobros ya creados, que solo necesitan el token. Y el desarrollador observó que el token y la clave siempre van juntos: sin la clave, Mercado Pago cobraría pagos que ningún aviso podría confirmar. La configuración se lee al arrancar, así que "no arrancar" muestra el problema al desplegar, antes de que entre un cliente, igual que hoy con un tiempo máximo que falta (D.3 y D.4). La revisión va en el adaptador de Mercado Pago y no en `MercadoPagoProperties`: el mensaje de un fallo al leer la configuración lo arma Spring, que podría mostrar los valores. La clave se lee sin los espacios de los extremos: el `.env` se lee como archivo de propiedades, y ahí un espacio final o unas comillas quedarían dentro de la clave y harían fallar todas las firmas. Se descartaron: seguir ofreciendo Mercado Pago con un error en el log (los clientes pagarían y sus pedidos quedarían sin confirmar) y escribir el error siempre que falte la clave (ruido en cada arranque sin Mercado Pago).
- **Dos tandas:** 1, la clave y el verificador (hecha, ver abajo); 2, la recepción, su manejador de errores y las pruebas por HTTP (hecha, ver abajo).
- **La tanda 1, hecha el 2026-11-24:**
  - `payment.mercadopago.webhook-secret`, de `MERCADOPAGO_WEBHOOK_SECRET` (en `application.yaml` y `.env.example`, con "sin comillas"; en producción, SSM, ADR 0006).
  - `MercadoPagoProperties` suma la clave (sin los espacios de los extremos) y el nombre de la pasarela, `PROVIDER`, que ahora comparten el adaptador y el verificador. **Su `toString` ya no muestra el token ni la clave**, solo si están (agregado al programar, sin decisión previa): un record escribe todos sus valores, y si algo llegara a escribir la configuración en el log, se verían.
  - `MercadoPagoGateway` revisa al crearse que estén las dos o ninguna.
  - `NotificationVerifier`, `IncomingNotification` (los encabezados y los parámetros de la dirección, con sus repeticiones; sin el cuerpo) y `NotificationVerification` (aceptado con referencia, aceptado sin referencia, o rechazado con su motivo), en `in/web`. `MercadoPagoNotificationVerifier`, en `in/mercadopago`, compara las firmas en tiempo constante (`MessageDigest.isEqual`).
  - `PaymentIncidents` suma `notificationRejected` y `notificationWithoutReference`; `NotificationRejection` va en `application/port/out`.
  - **Pruebas:** `MercadoPagoNotificationVerifierTest` (20, sin Spring, con las cinco firmas fijas: la completa, la del id en mayúsculas, sin `x-request-id`, sin id y la de un id solo de números con `type=payment`, que muestra que el tema no se filtra); `MercadoPagoCredentialsTest` (6: arranca solo lo de Mercado Pago con Spring y revisa que el texto completo del error de arranque nombre la variable que falta y no contenga el valor de la otra; también que `application.yaml` lea las dos de sus variables, que la clave quede sin los espacios de los extremos y que `toString` no muestre valores); `MercadoPagoGatewayTest` suma 3; `LogPaymentIncidentsTest` pasa a 40. Cuatro pruebas que ya existían suman una clave inventada (`PaymentTimeoutPropertiesTest`, solo porque el record tiene un parámetro más).
  - **Revisión del 2026-11-24 (rompiendo el código a propósito):** las pruebas detectaron los 41 cambios malos. A la primera sobrevivieron 2 de 38, que eran huecos de las pruebas: una parte sin "=" y una coma doble en medio de la firma (Java ya descarta sola la parte vacía del final, así que la prueba con la coma al final no probaba nada). Al repasar las pruebas contra cada decisión salieron 3 huecos más, ya cerrados y con su propio cambio malo: un `x-request-id` vacío, un aviso de otro tema y el nombre de las variables en `application.yaml`.
- **La tanda 2, hecha el 2026-11-24 y el 2026-11-25:**
  - `PaymentNotificationController`, en `in/web`: `POST /api/v1/payment-notifications/{pasarela}`. Recibe todos los verificadores y los separa por pasarela; si dos son de la misma, la aplicación no arranca. Una pasarela sin verificador → 404 sin línea.
  - Los parámetros salen de la dirección tal como llegó (`getQueryString`), decodificados como los decodifica el servidor (un `+` es un espacio) y con sus repeticiones. No se usan los parámetros del servidor, que mezclan los de un formulario en el cuerpo. Los encabezados también llegan con sus repeticiones.
  - **Una dirección mal codificada (por ejemplo, `%zz`) → 400 sin cuerpo y sin línea** (decidido al presentar la tanda, 2026-11-24, opción A). Mercado Pago nunca la manda, y sin esta regla el error de Java al decodificar habría llegado al manejador como un error interno (503 y una línea ERROR), algo que un aviso falso no debe poder provocar. Se descartaron ignorar solo ese valor (el rechazo diría "la firma no coincide" y haría pensar en la clave) y un motivo nuevo de rechazo (cambiaba la tanda 1 por un caso que Mercado Pago no produce).
  - Rechazado → `notificationRejected` y 401; bien firmado sin id → `notificationWithoutReference` y 200; con id → el coordinador: procesado o referencia desconocida → 200, reintentar → 503. Todas las respuestas, sin cuerpo. Un método distinto de POST (por ejemplo, un GET) no es un aviso: Spring lo rechaza antes de llegar a la ruta, y lo responde el manejador global (405 con su explicación).
  - `PaymentNotificationExceptionHandler`, solo para esa ruta y con la máxima prioridad: una excepción de Spring con un 4xx conserva su estado, sin cuerpo ni línea; todo lo demás, incluido un 5xx de Spring, → 503 sin cuerpo y una línea ERROR con el error completo. `PaymentExceptionHandler` pasa a cubrir solo `PaymentController` (`assignableTypes`). Precisión de la decisión 5: además de un error de programación del verificador, también uno de la línea que anota el rechazo (`LogPaymentIncidents`) llevaría al 503 sin pasar la firma, porque corre antes de saberlo; sus 40 pruebas cubren los valores raros que puede traer un aviso falso.
  - `RecordingPaymentIncidents`, de las pruebas, pasa a ser público para usarlo desde la prueba de la ruta (agregado al programar).
  - **Pruebas:**
    - `PaymentNotificationApiIntegrationTest` (25, nivel 2: HTTP, PostgreSQL real y WireMock, con el adaptador y el verificador de verdad; la referencia se guarda en mayúsculas): un aviso válido, con un cuerpo JSON como el de verdad (que no se lee), deja el pago `PAID` y el pedido `CONFIRMED`; uno repetido consulta otra vez y no cambia nada; una firma hecha con otra clave, la falta de firma, un `data.id` repetido y un `x-signature` repetido → 401 sin consultar; un `data.id` en el cuerpo de un formulario no cuenta; una referencia desconocida y un aviso de otro tema → 200 sin consultar; un aviso firmado sin id → 200 y su línea, también con un `data.id` sin "=" (sin valor); la dirección se decodifica como lo hace el servidor, con ocho casos: `%5A` y `%5a` son la "Z", un `%26` ("&") es parte del id porque se separa antes de decodificar, el nombre termina en el primer "=", un `+` es un espacio y un `%2B` es un "+", una letra con tilde en UTF-8 y un nombre disfrazado (`data%2Eid`); si Mercado Pago responde 500 → 503 sin cambios; una pasarela desconocida → 404; cuatro direcciones mal codificadas → 400.
    - `PaymentNotificationControllerTest` (7, nivel 3, con el coordinador y el verificador simulados): la base caída, un error de programación del coordinador o del verificador, una excepción de iniciar pagos y un 5xx de Spring → 503 con una sola línea, con el nivel ERROR en esa misma línea y el error completo; un 4xx de Spring se conserva sin línea; dos verificadores de la misma pasarela no dejan arrancar.
    - `StartPaymentApiIntegrationTest` suma 1: una petición inválida para iniciar un pago sigue respondiendo con su explicación (ProblemDetail).
  - **Revisión del 2026-11-24 y 2026-11-25 (rompiendo el código a propósito):** las pruebas detectan 27 de 28 cambios malos.
    - A la primera sobrevivieron 2 de 20. Uno era un hueco: que el manejador de los avisos cubriera todo el paquete (faltaba la prueba de `StartPaymentApiIntegrationTest`, ya agregada). El otro, quitar la prioridad del manejador de los avisos, no lo puede detectar ninguna prueba: sin ella Spring igual lo pone antes del global, solo por el orden en que encuentra las clases. Se deja la prioridad para no depender de eso.
    - Antes de romper el código, el repaso de las pruebas contra cada decisión encontró 2 huecos: que la ruta le pasara al verificador los `data.id` repetidos y los `x-signature` repetidos.
    - Una segunda revisión encontró 3 huecos más, cada uno con su cambio malo: que la línea del 503 se escribiera con otro nivel (las pruebas solo buscaban el texto), un parámetro sin "=" (si se rompía, una petición sin firma terminaba en 503 con línea ERROR) y la decodificación de un valor bien codificado. Para la decodificación se sumaron ocho casos, vigilados por seis cambios malos: disfraz en minúscula, decodificar antes de separar, separar en el último "=", el "+", otra tabla de letras y el nombre sin decodificar. Un caso pensado al principio, un "=" disfrazado, no detectaba ningún error que no detectara ya el del "&", y se cambió por un "=" sin disfrazar.
    - **Con el servidor de verdad** (una sonda temporal con Tomcat y peticiones escritas a mano, ya borrada): se comportó igual que las pruebas con MockMvc. La dirección mal codificada llega a la ruta y da 400 sin cuerpo; los encabezados y los `data.id` repetidos llegan con sus repeticiones; un `data.id` en un formulario no cuenta; un cuerpo JSON no molesta; un `+` llega como espacio; un GET da 405 con la explicación del manejador global.
  - **La dirección que se registra en el panel de Mercado Pago tiene que ser exacta:** `https://<dominio>/api/v1/payment-notifications/mercadopago`, en minúsculas y sin barra al final. Con una barra al final, o con `MercadoPago`, la respuesta es 404 y no se procesa ningún aviso (comprobado el 2026-11-25 con una sonda temporal). Se revisa al configurar producción (pendiente 67).

**Hechos del código actual que habrá que cambiar** (revisados el 2026-11-12 en `main`, 6f46a3c; estado al 2026-11-20 en `feat/payment-foundations`, `75adb8d`, parte 1 del PR 2, fusionada en `main` (#66). Los commits citados son los del PR #66; en `main` quedaron juntos en `78b131b`):
- `StartPaymentService.start` revisa el estado del pedido fuera de la transacción, y `PaymentAttemptService.reserve` ignora que `OrderHoldService.extendHold` no pudo extender la retención. Es la carrera del contexto.
  - **Resuelto (`3cc37f2`):** `reserve` bloquea el pedido y revisa su estado y su retención dentro de la transacción. `extendHold` corre con el bloqueo puesto, así que nadie cambia el pedido en medio.
- `PaymentAttemptService.attachCheckout` y `markFailed` guardan la fila entera con `save()`. No cumplen D.8.
  - **Resuelto (`cd67b6f`):** usan actualizaciones condicionales en JPQL (D.8).
- No hay bloqueo de fila sobre pedidos ni sobre pagos (D.7).
  - **En parte (`3cc37f2`):** el pedido se bloquea al iniciar un pago, con la operación pública de pedidos. **Falta** el bloqueo del pago, que usa el aviso (parte 2, paso 3).
  - **Resuelto en la parte 2 (paso 3, tanda 1, 2026-11-22):** el bloqueo del pedido por id y el del pago, con espera máxima (ver "El paso 3: procesar el aviso", arriba).
- No existe la operación de liberar una franja. `ReserveSlotService` solo reserva.
  - **Sigue pendiente (PR 3, con el job).**
- El pedido no tiene reglas de transición (sección C).
  - **Resuelto en el dominio (`f8ae2ae`):** `OrderStatus.canTransitionTo`. Pasar a sin franja y cancelar un pedido pendiente llegan con el job (PR 3).
  - **Resuelto en la parte 2 (`ca8054d`):** las operaciones que usa el aviso (confirmar, pasar a pagado sin franja y cancelar un pedido sin franja), en `OrderPaymentOutcomeService` (ver "El pedido ante un pago resuelto", arriba). El pedido ya lee `no_slot_since`, que antes no estaba en el código.
- `StartPaymentService.start` marca `FAILED` ante cualquier excepción de la pasarela, incluidos los tiempos agotados. Con P6 eso es correcto (D.3); falta guardar el motivo (P5).
  - No pone dinero en riesgo: la URL de pago solo llega al cliente después de `attachCheckout`, así que nadie puede pagar un intento que no tiene referencia.
  - **Resuelto:** el motivo se guarda desde `cd67b6f`, y su clasificación (precisión de P5) está en `75adb8d`.
- La espera por una conexión a la base es la de HikariCP por defecto (30 s), y no hay un tiempo máximo de espera de bloqueos (`lock_timeout`). Los dos pasan de los límites del aviso (D.4, P16).
  - **Resuelto en la parte 2 (paso 3, tanda 1, 2026-11-22):** Hikari espera 3 s (`3000`) y los bloqueos del aviso, 5 s (`payment.resolution.lock-timeout`). Ver D.4.
- `MercadoPagoGateway` usa un solo cliente HTTP con 5 s de conexión y 15 s de respuesta. La consulta del aviso necesita 3 s y 8 s (D.4).
  - **Resuelto en la parte 2 (`064b4a4`):** un segundo cliente, de 3 s y 8 s, para consultar y para cancelar (ver "El adaptador de la pasarela", arriba). Crear el cobro sigue con 5 s y 15 s.
  - **Desde la tanda 1 del paso 3 (2026-11-22):** los cuatro tiempos vienen de la configuración, no están fijos en el adaptador (D.4).
- **El comentario de la migración V10 no vale en un punto.** Dice que un estado desconocido del proveedor *"se guarda igual para poder alertar (A.14)"*. Contradice D.4 y A.14: con un resultado no reconocido no se guarda nada, y vale lo que dicen D.4 y A.14.
  - El comentario no se corrige: cambiar una migración ya aplicada cambia su huella, y Flyway no deja arrancar la aplicación en las bases donde ya corrió.
  - Error detectado el 2026-11-21.
- Si ya hay un pago `PENDING` sin cobro, `StartPaymentService.start` responde que el cobro se está creando, sin plazo. Falta cerrar el intento a medio crear pasado el plazo de gracia (D.3).
  - **Resuelto al iniciar otro pago (`3cc37f2`):** plazo de gracia de 1 minuto. El cierre desde el job sigue en el PR 3 (D.3).
- **Ningún componente cambia hoy el estado de un pedido de forma indirecta.** Sigue siendo cierto al 2026-11-20: la parte 1 solo cambia la retención, no el estado.
  - El único que escribe el estado es `CreateOrderService`, al crear el pedido.
  - `OrderPersistenceAdapter.save` solo inserta.
  - No hay escuchadores de eventos ni tareas programadas.
  - Esto vale para el código actual. El job, la bandeja de salida y la consola agregarán escrituras, y deben respetar la decisión A.4.

**Cuidado con Hibernate.** Dentro de la transacción, la primera lectura del pago debe ser la que lo bloquea. Si antes se leyó sin bloqueo, Hibernate devuelve la copia que ya tenía en memoria, con el estado viejo.
- **Comprobado y reforzado el 2026-11-22:** el riesgo es real (una prueba lo mostró). Los bloqueos por id que usan el aviso, la conciliación y el job (`OrderLockService.lockById` y `PaymentRepositoryPort.findByIdForUpdate`) vuelven a leer la fila después de bloquearla, así que ya no dependen de este orden. Sigue valiendo para `OrderLockService.lockByPublicCode`, el bloqueo al iniciar un pago, que no se cambió: ahí el pedido siempre es la primera lectura de la transacción.

**Pruebas que demuestran las reglas** (PostgreSQL real; WireMock en lugar de Mercado Pago):
- Dos avisos simultáneos del mismo pago: un solo cambio y un solo efecto (D.4).
- Un aviso que confirma mientras se inicia otro pago: no se crea un segundo cobro (D.7).
- El job y un aviso al mismo tiempo: no se libera la franja de un pedido confirmado (D.9).
- `attachCheckout` o `markFailed` tardíos no pisan un estado final (D.8).
- C2: retención vencida con `processing / in_process` y con `processing / pending_review_manual`, y después aprobación (A.2).
- Reembolso: el pago queda `REFUNDED` y el pedido no cambia (A.4).
- `failed / expired` con y sin cada una de las tres condiciones de A.18.
- `waiting_retry` antes y después del margen, con cada fila de A.19.
- `failed / failed` al vencer la retención (A.20).
- Aprobación de un intento `EXPIRED` en cada estado del pedido de A.21, incluido con otro intento `PENDING`.
- Aprobación de un intento cerrado con otro intento `PENDING`: la cancelación se pide solo después del commit. Si el guardado falla, no se pide. Si la cancelación falla, el pago y el pedido quedan confirmados, el aviso responde 200 y se registra el error. Un reintento del aviso no vuelve a pedirla (A.21).
- Aprobación con `hold_expires_at` vencido y la franja todavía asignada: el pedido queda `CONFIRMED`, por el aviso, por el job y por la conciliación (D.10).
- Aprobación cuando el job ya liberó la franja: `PAID_WITHOUT_SLOT`.
- Pedido `PENDING_PAYMENT` sin la franja asignada: no se confirma; se registra un error operativo (D.10).
- Dos pagos aprobados en un mismo pedido, y una order con dos transacciones aprobadas: un solo `PAID` por order, error operativo y alerta (A.22).
- La conciliación no pisa lo que ya resolvió un aviso (A.17).
- Si la pasarela no responde al crear el cobro, o falla el guardado de `attachCheckout`, el cliente no recibe la `checkout_url`, y la URL no aparece en los logs ni en el mensaje de error (D.3).
- Un intento `PENDING` sin referencia, pasado el plazo de gracia, se cierra como `FAILED` al iniciar otro pago y en el job (D.3).
- El aviso responde 503 sin cambiar nada si la pasarela no responde, si no hay conexión a la base a tiempo o si el bloqueo tarda más de su límite (D.4).
- El servicio de procesamiento del aviso se prueba sin HTTP, con "pasarela + referencia del cobro" (D.4).
- Un aviso con una referencia desconocida responde 200, no consulta a la pasarela y no crea ningún pago (D.4).
- Un aviso con la firma inválida, o sin firma, responde 401 y no consulta a la pasarela; sin token ni clave se rechazan todos, y con solo uno de los dos la aplicación no arranca (D.4).
- La ruta del aviso por HTTP: un aviso válido confirma el pedido; los repetidos llegan al verificador y se rechazan; un `data.id` en el cuerpo no cuenta; una pasarela desconocida da 404 y una dirección mal codificada 400, los dos sin línea; lo que falla por dentro da 503 con una línea ERROR; ninguna respuesta lleva cuerpo (D.4; F, "El paso 4", tanda 2).
- **La consulta del adaptador** (WireMock):
  - cada par conocido da su resultado;
  - `created` sin detalle y `created / created` dan `UNCHANGED`;
  - `processing` sin detalle, un detalle `""`, uno de 51 caracteres, uno con `\u0000`, uno con un `\ud800` suelto, uno con mayúsculas y uno con un salto de línea dan `UNRECOGNIZED`;
  - uno de 50 caracteres en `failed` da `UNCHANGED`;
  - crear un `GatewayStatus` conocido con un valor fuera de formato falla;
  - en el log, el valor sale recortado y escapado, y lo que se guarda no cambia.
- **La marca de A.22:**
  - una sola transacción `processed` con `paid_amount` igual al total no la enciende (como la Order 3);
  - la encienden dos `processed`, ninguna `processed`, una suma mayor que el total y un monto ausente o ilegible;
  - con la marca encendida, el pago queda `PAID`.
- **El vencimiento de A.18:**
  - justo en el vencimiento da `EXPIRED`;
  - un segundo antes da `UNCHANGED` (A.20);
  - se prueban `PT15M`, `PT24H`, `P1D` y una fecha con zona `-05:00`;
  - una fecha ausente o ilegible da `UNRECOGNIZED`.
- **Las respuestas anómalas de la consulta** (401, 403, 404, 429, 400, 200 que no es JSON, otro `id`): no cambian nada, el aviso responde 503 y el error no muestra el cuerpo.
- **La cancelación:**
  - 200 con `canceled / canceled` da `CANCELLED`;
  - 409 `order_already_canceled` da `ALREADY_CLOSED`;
  - 409 `cannot_cancel_order` da `NOT_CANCELLABLE`;
  - 423, 500, un tiempo agotado y un 200 ilegible dan `UNCONFIRMED`, sin lanzar excepciones;
  - cada llamada lleva una llave distinta con el prefijo del pedido y el pago;
  - cada cancelación deja una línea en el log.

### G. Cuestiones pendientes

Salvo las marcadas como resueltas, ninguna de estas cuestiones está decidida. Las alternativas se listan sin elegir.

- **P1. Resuelta el 2026-11-13:** varios intentos por pedido, con límite (A.8 y A.9).
  - *Por qué la retención no se extiende sin fin* (comprobado en el código el 2026-11-12):
    - `hold_limit_at` se fija al crear el pedido, y la entidad lo marca `updatable = false`;
    - la base exige `hold_expires_at <= hold_limit_at` (`ck_order_hold`, migración V9);
    - la consulta `updateHold` vuelve a comprobar el tope.

    La **fecha** no pasa de los 51 minutos. La **liberación** depende de que corra el job (P17).
  - *Queda para la segunda etapa:* reconciliar el ADR 0014, cuyo punto 3 dice "reintentar crea un pedido nuevo".
- **P2. Resuelta el 2026-11-13:** la franja se mantiene hasta que vence la retención del pedido (A.10). Coincide con el código actual, en el que `extendHold` nunca acorta.
  - La extensión de la retención en cada intento quedó aprobada en A.11.
  - *Queda para la segunda etapa:* reconciliar las consecuencias del ADR 0013 ("se libera el cupo apenas el proveedor rechaza o vence").
- **P3. Resuelta el 2026-11-13:** el vencimiento del cobro no cancela el pedido; lo cancela el vencimiento de la retención (A.12).
  - *Queda para la segunda etapa:* reconciliar el ADR 0014 (punto 3: "si el pago vence, el pedido se cancela"). La decisión sigue al ADR 0012 (punto 9: vencer el cupo es asunto del pedido; vencer el pago, del proveedor).
- **P4. Resuelta el 2026-11-15:** la regla central del aviso está en D.4, con su secuencia y su tabla de decisión. Reemplaza el ADR 0014, punto 5.
- **P5. Resuelta el 2026-11-14:** un solo estado `FAILED`, más un motivo en el campo de motivo del pago (F).
  - `FAILED` solo significa que **no se pudo crear el cobro**. El rechazo del banco no lleva a `FAILED`: el pago sigue `PENDING`, porque el cliente puede reintentar en el mismo checkout (A.19 y A.20).
  - Motivos de `FAILED`:
    - **"rechazada por la pasarela":** la pasarela respondió que la petición no era válida (por ejemplo, un monto con centavos);
    - **"creación sin confirmar":** la pasarela no respondió, o el intento quedó a medio crear (D.3, P6).
  - **Precisión del 2026-11-20: qué errores 4xx cuentan como "rechazada por la pasarela".** Solo vale para crear una order de Checkout Pro (`POST /v1/orders`, `processing_mode: manual`). No es una regla para otros endpoints de Mercado Pago ni para otras pasarelas. Se basa en la referencia oficial de ese endpoint, consultada el 2026-11-20.
    - **Regla conservadora, una sola para los cuatro HTTP reconocidos (400, 401, 403 y 422):** "rechazada" solo si el HTTP está reconocido, la respuesta trae al menos un código de error y **todos** sus códigos están en la lista de ese HTTP. Cualquier otra cosa es "creación sin confirmar". Así nunca se afirma que una order no existe sin que Mercado Pago lo diga.
    - **No hay rechazo financiero en este punto:** crear la order no cobra nada. El rechazo del banco llega después, con el aviso, y no lleva a `FAILED` (A.19 y A.20).

      | Respuesta | Motivo |
      |---|---|
      | 400 con **todos** sus códigos entre los de petición mal hecha (`json_syntax_error`, `required_properties`, `unsupported_properties`, `minimum_properties`, `property_type`, `property_value`, `order_items_total_amount_mismatch`, `invalid_total_amount`, `empty_required_header`, `invalid_idempotency_key_length`) | Rechazada |
      | 401 con **todos** sus códigos entre `401` (token incorrecto; la referencia usa ese texto como código) e `invalid_credentials` | Rechazada |
      | 403 con **todos** sus códigos entre `forbidden` y `pa_unauthorized_result_from_policies` | Rechazada |
      | 422 con **todos** sus códigos iguales a `unprocessable_entity` | Rechazada |
      | 400, 401, 403 o 422 con algún código que no está en la lista de ese HTTP (por ejemplo `idempotency_validation_failed` en un 400), con un error sin `code`, sin el campo `errors`, con `errors` vacío, o con el cuerpo vacío o ilegible | Sin confirmar |
      | 409 `idempotency_key_already_used` y 423 `resource_locked`: la order pudo crearse con esa llave | Sin confirmar |
      | 429 y cualquier otro 4xx: Mercado Pago no garantiza que no se creó | Sin confirmar |
      | 5xx, tiempo agotado, conexión cortada o respuesta sin `checkout_url` | Sin confirmar |

    - Los códigos se leen del campo `code` de cada elemento de `errors` en la respuesta, no buscando texto en el cuerpo.
    - No cambia ningún estado de `Payment`. Equivocarse de motivo no mueve dinero, porque la URL solo llega al cliente después de guardarla (D.3). El motivo correcto importa para la operación y para la mejora futura de P6, que repite la petición con la misma llave y puede recibir un 409 o un 423 con la order ya creada.
  - Para el cliente no cambia nada: en los dos casos ve "No pudimos iniciar el pago. Intenta de nuevo" (A.23). El motivo sirve para la operación.
  - Se descartan dos estados (`FAILED_BY_BANK` y `FAILED_BY_SYSTEM`): el del banco nunca se usaría, y el otro ya es `FAILED`. No hace falta migrar el estado del pago por esto.
- **P6. Resuelta el 2026-11-14:** no hay estado `UNKNOWN`. Una creación de cobro sin respuesta, o un intento a medio crear pasado el plazo de gracia, se cierra como `FAILED` con el motivo "creación sin confirmar", porque nadie puede pagarlo. Una consulta o cancelación sin respuesta no cambia nada (D.3).
  - **Mejora futura, cuando el sistema esté terminado:** recuperar el enlace en lugar de mostrar el error. Si Mercado Pago no responde al crear el cobro, se repite la petición con la misma llave de idempotencia. Si Mercado Pago ya lo había creado, devuelve el mismo enlace y el cliente va a pagar sin ver un error ni volver a pulsar "Pagar".
    - Solo ayuda cuando Mercado Pago tarda, no cuando se cae nuestra aplicación.
    - Puede duplicar la espera (hasta unos 30 segundos) antes del error.
    - Antes hay que comprobar V4.
    - Es segura, porque solo un enlace llega al cliente, y se añade sin cambiar lo decidido.
- **P7. Otros estados del proveedor al vencer la retención.**
  - *Resuelto:*
    - el caso 1, el cobro sigue abierto (`created`), en A.13, junto con la regla de no liberar con un resultado desconocido;
    - el caso 2, `processing / pending_review_manual`, que se incorpora a C2 (A.2);
    - el caso 3, `action_required / waiting_capture`, como estado no soportado (A.14);
    - el caso 4, cuando Mercado Pago no responde: no se libera y hay una alerta a los 15 minutos de `hold_expires_at` (A.15).
  - **P7 queda resuelta.** Queda pendiente el mecanismo de las alertas (P11).
- **P8. Resuelta el 2026-11-13:** el pedido pasa a `CANCELLED`, solo con un estado definitivo reconocido (A.16). Quedan aparte el mensaje al cliente (P11); quién revisa estos pedidos si no llega el aviso quedó en A.17.
- **P9. Un reembolso visto con el pago todavía `PENDING`.**
  - *Falta:* qué hacer si el primer estado definitivo que vemos es `refunded` (por ejemplo, se perdió el aviso de la aprobación).
  - *Alternativas:*
    - registrar la aprobación y luego el reembolso, con lo que el pedido quedaría confirmado;
    - pasar el pago directo a `REFUNDED`, sin confirmar el pedido.
  - *Condiciona:* la tabla B. No cambia la decisión A.4, que cubre `PAID → REFUNDED`.
  - *Mientras tanto:* el aviso no cambia nada y genera un error operativo y una alerta (D.4).
- **P10. La gestión de la florista sobre `PAID_WITHOUT_SLOT`.**
  - *Falta:* si el pedido sale algún día de ese estado en el sistema (a `CONFIRMED` con otra franja, o a `CANCELLED`), o si se gestiona por fuera.
  - *Condiciona:* la fila `PAID_WITHOUT_SLOT → ?` (C). No bloquea el PR 2; la consola llega en la fase 4.
- **P11. El mecanismo de los avisos a la florista y al cliente.**
  - *Falta:* cómo y en qué PR se avisa (A.4, A.5 y A.7).
  - *Alternativas:*
    - en los PR de pagos solo queda el estado registrado, y los avisos llegan con el correo;
    - adelantar la bandeja de salida (ADR 0014, punto 4).
  - *Contradicción:* el ADR 0014 (punto 4) dice que "los PR de pagos no la necesitan".
- **P12. El módulo dueño del job.**
  - *Falta:* en qué módulo vive el job de vencimiento.
  - *Contradicción:* el ADR 0012 (punto 9) dice que vencer el cupo es asunto del pedido y que antes se consulta al proveedor. Si el job vive en pedidos, pedidos depende de pagos, y el ADR 0014 (punto 4) exige "pagos depende de pedidos… sin ciclos".
  - *Alternativas:*
    - el job vive en pagos y llama a pedidos;
    - el job vive en pedidos y consulta al proveedor por un puerto que implementa pagos.
- **P13. Resuelta el 2026-11-15: el cambio de opción de pago** (cambiar de medio o de pasarela con un pago `PENDING`), en tres partes.
  - *Por qué hace falta:* el checkout de Mercado Pago solo muestra el medio que el cliente eligió (`not_allowed_types` excluye los demás). "Pagar con otro medio" dentro del checkout solo permite otra tarjeta, no pasar de tarjeta a PSE.
  - *Resuelto (parte 1, 2026-11-15): se implementa en un PR propio, el **PR 2b**, después de integrar el PR 2.*
    - **Mientras tanto se mantiene el 409** actual ("ya tienes un pago en curso").
    - **Nunca hay dos cobros abiertos para un mismo pedido.** El cobro nuevo solo se crea después de **verificar que el anterior ya no se puede pagar**:
      - si el cobro anterior ya está cerrado (por ejemplo, venció), no hace falta cancelarlo;
      - si hay que cancelarlo, no basta con pedirlo: se vuelve a consultar y solo vale `canceled / canceled`, igual que en A.13;
      - si la consulta muestra que ya se pagó, no se crea nada y se aplica la aprobación (D.10);
      - si la pasarela no responde, o la respuesta es ambigua, no se crea nada.
    - **El PR 2b reutiliza la lógica del PR 2; no crea un segundo mecanismo:**
      - la consulta del estado y su traducción son las del adaptador del aviso (D.4);
      - aplicar el resultado pasa por el mismo punto de decisión de D.10 (que ya incluye el cambio de opción entre sus caminos);
      - la cancelación es la misma del job (A.13), con una llave nueva en cada llamada (cambiado el 2026-11-22).
  - *Resuelto (parte 2, 2026-11-15): qué se hace según el estado del cobro anterior.* Si es la misma opción (el cliente recargó la página), se devuelve el mismo cobro, como hoy. Si es otra opción:

    | El cobro anterior está… | Qué se hace | Respuesta al cliente |
    |---|---|---|
    | Sin referencia, dentro del plazo de gracia (D.3) | Nada | 409: "Tu pago se está iniciando; espera un momento" |
    | Sin referencia, con el plazo de gracia vencido | Se cierra como `FAILED`, "creación sin confirmar" (D.3), y se crea el nuevo | Va al pago nuevo |
    | `created` (sin detalle, o `created / created`) | Se cancela (A.13), se vuelve a consultar y, solo con `canceled / canceled`, se crea el nuevo | Va al pago nuevo |
    | `action_required / waiting_retry` | Igual que `created`. Si la pasarela no lo deja cancelar, o no confirma `canceled / canceled`, no se crea nada (V6) | Si se pudo, va al pago nuevo. Si no, 409: "Tu pago anterior sigue abierto; podrás cambiar de medio cuando venza, a las HH:MM" (vencimiento del cobro) |
    | `processing / in_process` o `processing / pending_review_manual` | Nada: no se puede cancelar y puede aprobarse | 409: "Tu pago está en revisión; espera el resultado" |
    | Aprobado (`processed / accredited`) | Se aplica la aprobación (D.10). No se crea nada | "Tu pago ya se aprobó" |
    | Cerrado (D.4: `canceled / canceled`, `canceled / expired` o `failed / expired` con las condiciones de A.18) | Se registra el cierre (D.4) y se crea el nuevo | Va al pago nuevo |
    | `failed` sin cierre confirmado (A.20), no reconocido, respuesta ambigua o sin respuesta | Nada | 409 o 503: "No pudimos cambiar el medio de pago ahora; intenta en un momento" |

    - **Para crear el nuevo**, la retención tiene que seguir vigente y el pedido no puede haber llegado al tope de intentos (A.9), revisados con el pedido bloqueado. Si no se cumple, no se hace el cambio.
    - **Cerrar el anterior y guardar el nuevo intento van en la misma transacción**, con el pedido bloqueado y después el pago (D.7), con actualización condicional sobre el anterior (D.8). Así nada se cuela entre los dos pasos.
    - **Las llamadas a la pasarela** (consultar, cancelar y crear el cobro nuevo) van fuera de la transacción (D.6). Crear el cobro nuevo sigue los pasos del inicio de un pago (D.3).
    - **Probado el 2026-11-22 (V6):** una order en `waiting_retry` sí se cancela y queda `canceled / canceled`, y el cliente ya no puede pagarla, ni siquiera desde una pestaña abierta antes. La tabla sigue exigiendo `canceled / canceled` confirmado por la consulta antes de crear el nuevo.
  - *Resuelto (parte 3, 2026-11-15): el intento cerrado por cambiar de opción **cuenta** para el tope de 5 (A.9)*, porque llegó a crear un cobro.
    - El tope limita cuántos cobros abre un pedido, y cada cambio de opción abre uno. Si no contara, como los reintentos dentro del checkout tampoco cuentan, alguien podría abrir cobros sin límite durante los 51 minutos, por ejemplo para probar tarjetas robadas.
    - Si el pedido llega al tope, el cambio no se hace y el cliente ve "Llegaste al máximo de intentos de pago para este pedido" (A.23). Puede crear un pedido nuevo con su carrito (A.9).
    - Si 5 resulta poco en la práctica, se cambia el ajuste en la base de datos (A.9).
  - *Queda por actualizar:* `docs/plan.md` dice que el cambio de opción llega con el PR 2; el ADR 0014 (precisión del 2026-11-12) también, y se reconcilia en la segunda etapa.
- **P14. La tabla completa de traducción desde Mercado Pago.**
  - *Ya cubierto por decisiones aprobadas:*
    - `processed / accredited` → `PAID`;
    - `processing / in_process` y `processing / pending_review_manual` → sigue `PENDING` (A.2);
    - `canceled / expired` → `EXPIRED` (ADR 0012, punto 9);
    - `canceled / canceled` → `CANCELLED` (A.13 y A.16);
    - `refunded` → `REFUNDED` (A.4);
    - `action_required / waiting_capture` → sin cambios, error operativo y alerta (A.14);
    - `failed / expired` con condiciones → `EXPIRED` (A.18, provisional);
    - `failed / failed` y `failed` con otros detalles → sigue `PENDING` (A.20, provisional);
    - `action_required / waiting_retry` → sigue `PENDING` (A.19);
    - `created`, sin detalle o `created / created` → sigue `PENDING` (D.4; al vencer la retención, el job lo cancela, A.13). Agregado el 2026-11-22: Mercado Pago no envía el detalle de una order recién creada (H, comprobaciones del 2026-11-22).
  - *Falta:*
    - `canceled` con otro detalle distinto de `expired` y `canceled`;
    - `processed / partially_refunded`;
    - cualquier detalle de `processing` que no esté en A.2;
    - valores de transacción distintos de `failed`, `processed` y `processing` (hoy, no reconocidos: A.19).
- **P15. Resuelta el 2026-11-14:** una aprobación confirma el pedido aunque `hold_expires_at` haya pasado, mientras la franja siga asignada (criterio común de D.10). Coincide con la fila de aprobación de A.13.
- **P16. Resuelta el 2026-11-15:** las respuestas HTTP del aviso y los tiempos máximos, en D.4.
  - Parte 1: se procesa dentro de los 22 segundos, con tiempos máximos por paso, y la recepción va separada del procesamiento para poder pasar a "responder primero y procesar después".
  - Parte 2: ante una referencia desconocida se responde 200, se registra y nunca se crea un pago.
  - Parte 3: ante una firma inválida o ausente se responde 401, sin procesar nada; sin límite de antigüedad por ahora (V8).
- **P17. Si el job no corre.**
  - *Falta:* qué se hace si el job deja de correr. El tope de 51 minutos es una fecha, no una acción: la franja solo se libera cuando el job corre.
  - *Condiciona:* el alcance del job (E).
- **P18. Resuelta el 2026-11-14:** conciliación periódica, con alerta a las 24 horas (A.17).
- **P19. Los reintentos dentro del checkout de cada pasarela.**
  - *Resuelto para Mercado Pago:* pertenecen al mismo intento (A.8 y A.19).
  - *Falta para Wompi:* si nuestro intento corresponde a una referencia; cuándo se cierra (la última transacción definitiva, pasados los 3 minutos de reintento, sin otra `PENDING`); si su API permite buscar transacciones por referencia; qué medios se pueden cancelar.
  - *Lo que dice Wompi (consultado el 2026-11-13):* si el primer intento falla, el cliente tiene 3 minutos para pagar con otro medio; eso crea una segunda transacción con la misma referencia, y una transacción rechazada no pasa a aprobada.
  - Se decide al diseñar el adaptador de Wompi.
- **P20. Consulta a Mercado Pago sobre Checkout Pro vía Orders (no bloqueante).**
  - ¿`failed` (con detalle `failed` y con `expired`) es terminal?
  - ¿`failed / expired` y `action_required / waiting_retry` son estados oficiales de Checkout Pro?
  - ¿Por qué un mismo rechazo de prueba da a veces `processing` y a veces `waiting_retry`?
  - ¿Se puede cancelar una order en `waiting_retry`, y qué ve el cliente después?
  - ¿Se puede pagar entre el vencimiento del cobro y el cambio de estado?
  - ¿Una transacción rechazada puede aprobarse? ¿Puede haber dos transacciones aprobadas en una order?
  - ¿Hay un plazo máximo para `processing`?
  - ¿Qué avisos se envían en cada transición?
  - ¿Cuál es el `expiration_time` mínimo?
  - *Si la respuesta contradice A.18 a A.20, se revisan esas reglas y A.16.*

### H. Comprobaciones en el sandbox de Mercado Pago

- **V1. Incertidumbre documentada, no bloqueante (cerrada de forma provisional el 2026-11-14).** Pagar con un rechazo (OTHE) y después con una aprobación (APRO) en el mismo checkout. ¿`failed` es definitivo? ¿Cómo se comporta el reintento?
  - **Situación:** no se ha confirmado si `failed` es un estado terminal en Checkout Pro vía Orders. No bloquea la implementación: se maneja con las reglas operativas provisionales A.18 a A.21, y la consulta a Mercado Pago es P20.
  - **Se revisa si:** Mercado Pago responde P20; aparece en producción una aprobación sobre un intento cerrado; o llega un par de estado y detalle no visto antes.
  - *Las orders se nombran "Order 1" a "Order 4": sus ids reales del sandbox no se escriben en el repositorio (ADR 0002).*
  - **Observación del sandbox, 2026-11-13 (checkout de 15 minutos).** Dos pagos con la Mastercard de prueba, como invitado:

    | Order | Titular | Pago enviado | Estado inicial | Estado posterior | Detalle de la transacción | Último cambio |
    |---|---|---|---|---|---|---|
    | Order 1 | OTHE | ≈ 05:25 UTC | `processing / in_process` | `failed / failed` | `rejected_by_issuer` | 14:06:15 UTC |
    | Order 2 | FUND | ≈ 05:33 UTC | `processing / in_process` | `failed / failed` | `insufficient_amount` | 14:05:55 UTC |

    - La página de pago no mostró un rechazo, sino "Estamos procesando tu pago".
    - Las dos orders seguían `processing / in_process` en las consultas de las 05:26, 05:28, 05:33 y 06:09 UTC.
    - Las dos aparecieron `failed / failed` en la consulta de las 18:16 UTC.
    - El cambio ocurrió unas **8 horas y media** después del pago.
    - Al volver a abrir el enlace de pago de la order de OTHE, mientras estaba `processing`, Mercado Pago lo redirigió a "No se puede continuar con este pago". No fue posible reintentar con APRO en ese checkout.
    - **El motivo específico del rechazo está en la transacción** (`transactions.payments[].status_detail`), no en la order, cuyo detalle es solo `failed`.
  - **Observación del sandbox, 2026-11-13 y 2026-11-14 (checkout de 24 horas, solo para la prueba).**

    | Order | Prueba | Resultado |
    |---|---|---|
    | Order 3 | OTHE y después APRO en el mismo checkout | `action_required / waiting_retry` (transacción `failed / rejected_by_issuer`) y, a los 70 segundos, `processed / accredited` con dos transacciones |
    | Order 4 | OTHE, sin tocar después | `waiting_retry` desde las 18:33:38 del 2026-11-13; **`failed / expired`** a las 18:34:09 del 2026-11-14, 2 min 41 s después del vencimiento. Ninguna transacción nueva (consultado a las 21:45 del 2026-11-14) |

  - **Lo que demuestran las dos observaciones:**
    - la transición `processing → failed` existe, aunque no aparece en el ciclo documentado;
    - el rechazo de una transacción no cierra la order;
    - una order en `waiting_retry` admite otra transacción, que puede aprobarla;
    - al vencer, una order con transacciones rechazadas queda `failed / expired`.
  - **Lo que no demuestran:**
    - que `failed` sea irreversible;
    - por qué el mismo rechazo dio `processing` en una prueba y `waiting_retry` en la otra;
    - que los pagos reales tarden lo mismo, o que producción se comporte igual;
    - que `capture_mode: automatic_async` sea la causa de la demora.
  - **Comprobación pendiente, no bloqueante (V1a):** ¿se puede pagar una order en `failed / failed` con su checkout todavía vigente?
- **V2. Hecha el 2026-11-13.**
  - Una order `created`, sin pagar, se cancela con `POST /v1/orders/{id}/cancel`. Responde HTTP 200 y la order queda `canceled / canceled`. Su enlace de pago lleva a "No se puede continuar con este pago".
  - Una order pagada (`processed / accredited`) responde HTTP 409 con el código `cannot_cancel_order`, y no cambia nada. El mensaje dice que solo se cancelan orders `action_required` o `created`.
  - Lo confirma la referencia oficial del endpoint, consultada el 2026-11-13: solo se cancelan esas dos, el éxito es un 200 y `X-Idempotency-Key` es obligatoria.
  - Una cancelación nuestra deja el detalle `canceled`; un vencimiento deja `expired`. Así se distingue uno del otro.
- **V2b. Hecha el 2026-11-22.** La pregunta era qué responde Mercado Pago al cancelar dos veces la misma order, con la misma llave y con otra distinta. El resultado completo está en "Comprobaciones del 2026-11-21 y del 2026-11-22", más abajo:
  - con la **misma llave** y la misma order, repite el 200 idéntico;
  - con una **llave nueva**, responde 409 `order_already_canceled`.
  
  El diseño de A.13 sigue sin depender de esa respuesta: ante cualquier cosa que no sea un 200 claro, vuelve a consultar.
- **V3. Hecha el 2026-11-23, salvo los reembolsos.** La pregunta era el nombre real del tema de los avisos (`order`, `orders` u `orders_v2`; las páginas oficiales no coinciden), y si los reembolsos (`refunded`) llegan por el mismo tema. Se probó con ngrok y un receptor temporal, fuera del repositorio, sobre una order de prueba pagada con APRO.
  - El tema es **`order`**:
    - en la dirección del aviso llegan `type=order`, `data.id` y `data.external_reference`;
    - en el cuerpo llegan `type: order` y `action: order.processed`, con `data.id`, `status` y `status_detail`.
  - Crear la order no mandó ningún aviso. Solo llegó uno, al pagarla.
  - **Las simulaciones del panel no se parecen al aviso real:**
    - la de pagos llega con `type=payment`;
    - la de orders trae `data.type: point` y un id corto de prueba;
    - las dos traen un encabezado `x-retry` que el aviso real no trae.

    No sirven para probar la recepción.
  - **Falta:** saber si un reembolso llega por el mismo tema. Queda para el pendiente 67.
- **V5. Hecha el 2026-11-13.** Tres orders creadas por nuestra integración (una aprobada, una en revisión y una cancelada) devuelven `type: online`, `processing_mode: manual` y `capture_mode: automatic_async` al consultarlas con `GET /v1/orders/{id}`. Se leyó con la consulta, no con la respuesta de creación, que no guardamos; según la guía de Checkout Pro, la respuesta de creación trae el mismo valor.
  - *Dato relacionado con V1, sin comprobar:* la referencia dice que con `automatic_async` "la order puede permanecer en status=processing esperando actualización asíncrona". Podría explicar por qué OTHE y FUND quedaron `processing / in_process`. Es una hipótesis, no una conclusión.
- **V4 (para la mejora futura de P6; no bloquea).** Repetir la creación de un cobro con la misma llave de idempotencia: ¿devuelve la misma order? Solo hace falta para la mejora futura de P6.
- **V6. Hecha el 2026-11-22.** Una order en `action_required / waiting_retry` **sí se cancela**. Queda `canceled / canceled`, y su transacción rechazada pasa a `canceled / canceled_transaction`. Desde la pestaña que el cliente ya tenía abierta, el checkout todavía muestra el formulario de pago, pero **no deja pagar** ("Lo que querías pagar ya no se encuentra disponible"). El detalle está en "Comprobaciones del 2026-11-21 y del 2026-11-22".
- **V7. Hecha el 2026-11-22.** Mercado Pago acepta un `expiration_time` de 30 segundos (`PT30S`); no se probó uno menor. Las orders con 30 segundos y con 1 minuto pasaron a `canceled / expired` entre 2,3 y 3 minutos después de vencer, igual que los 2,5 minutos observados con 15 minutos.
- **V8. Hecha en parte el 2026-11-23.** La pregunta era el formato exacto de la firma de los avisos de Orders: cómo se arma el texto que se firma (con `x-request-id`, el id del recurso y `ts`), y si `ts` cambia en cada reintento. La página de avisos lo explica en una pestaña ("Sin SDKs") que no se pudo leer. Se comprobó con el aviso real de V3.
  - **El encabezado:** `x-signature: ts=…,v1=…`. `ts` está en segundos y es unos 4 s anterior a la llegada.
  - **El texto que se firma:** `id:{data.id};request-id:{x-request-id};ts:{ts};`, con HMAC-SHA256, la clave del panel y el resultado en hexadecimal.
  - **El id va en minúsculas.** El id real de la order viene en mayúsculas y la firma solo coincide con su versión en minúsculas. En las simulaciones no se nota, porque sus ids son solo números. Sirve el `data.id` de la dirección o el del cuerpo: son iguales.
  - **Sin respuesta: si `ts` cambia en un reintento.**
    - El receptor respondió 500 al aviso real y Mercado Pago no lo reenvió en unas 3 horas.
    - El panel mostró ese envío como **502**, aunque el receptor y ngrok registraron 500. No se encontró por qué.
    - Queda para el pendiente 67.
  - **Para D.4:** la antigüedad del aviso sigue sin limitarse.
- **V9 (hecha en parte el 2026-12-02, no bloqueante): ¿Mercado Pago borra las orders vencidas después de unos días?**
  - **Lo observado:**
    - la Order 4 (`failed / expired`, creada el 2026-11-13) respondía 200 el 2026-11-21, y responde **404** el 2026-11-22, en dos consultas separadas por unas horas;
    - las orders `failed / failed`, `canceled / canceled` y `processed / accredited` del 2026-11-12 y del 2026-11-13 siguen respondiendo 200;
    - otras cuatro orders de prueba antiguas, de las que no se anotó el estado, ya daban 404 el 2026-11-21.
    - **El 2026-12-02** (consulta de solo lectura de las 14 orders de prueba que aparecen en las conversaciones; el script no muestra ids): 5 dan 404 y 9 siguen respondiendo 200, todas en un estado final que no es de vencimiento: 4 `processed / accredited`, 2 `failed / failed` y 3 `canceled / canceled`. **Ninguna de las que siguen está vencida** (`canceled / expired` o `failed / expired`): la `canceled / expired` y la de OTHE del 2026-11-22 no aparecen entre ellas. Las más antiguas que siguen son del 2026-11-12 (20 días).
  - **Respuesta probable:** sí. Las orders vencidas desaparecen a los días (la Order 4, en menos de 9 días; las del 2026-11-22, en menos de 10), y las pagadas, rechazadas o canceladas a mano siguen al menos 20 días. No se sabe el plazo exacto, y como el script no muestra ids, la relación entre cada 404 y su estado anterior se deduce de los estados que siguen, no se ve.
  - **Por qué importa:** con D.4 y la decisión del adaptador (F, punto 2), un 404 cuenta como "no respondió". Un pago cuya order desapareciera no se resolvería nunca por consulta. Lo cubre la alerta de 24 horas de A.17, pero conviene saberlo.
  - **Para el PR 3:** al decidir la conciliación (A.17), contar con que la order de un pago que venció hace días puede dar 404, y entonces la consulta no lo resuelve nunca (lo cubre la alerta de 24 horas).

#### Comprobaciones del 2026-11-21 y del 2026-11-22 (para el paso 1 de la parte 2 del PR 2)

**Por qué se hicieron.** Antes de construir la consulta y la cancelación en el adaptador, se revisó qué devuelve Mercado Pago de verdad. Hubo tres motivos:
- la documentación no dice cómo se comporta la llave de idempotencia al cancelar (V2b);
- las páginas oficiales no coinciden entre sí;
- una regla aprobada (la llave fija por pago de A.13 y P13) se apoyaba en un comportamiento que nadie había comprobado.

**Cómo se hicieron.**
- Solo en el sandbox, con el token de pruebas leído del `.env` sin mostrarlo.
- Se usaron scripts fuera del repositorio que solo imprimen estados, detalles, montos y códigos de error.
- Se crearon 19 orders de prueba de 98.000. Todas terminaron canceladas o vencidas, y ninguna quedó pagada: solo en la prueba de V6 se intentó pagar.
- Los dos pagos de V6 los hizo quien desarrolla, como invitado, con las tarjetas de prueba publicadas por Mercado Pago (titulares OTHE y APRO). Con un correo que no era de usuario de prueba, el checkout respondió *"Una de las partes con la que intentas hacer el pago es de prueba"*.
- Ningún id real se escribe aquí (ADR 0002): las orders se nombran por lo que se probó.

**Resultados.**

| # | Prueba | Resultado |
|---|---|---|
| 1 | Consultar una order recién creada, con tarjeta, con PSE, sin `payment_method` y con vencimientos de 30 s, 1 min y 15 min; a los 0, 3, 15 y 45 s y cada 30 s durante 7 min; y después de abrir el checkout y el formulario de tarjeta sin pagar | Siempre `status: created` **sin la clave `status_detail`**, tanto al crear como al consultar |
| 2 | Cancelar una order `created` | 200 → `canceled / canceled` |
| 3 | Repetir la cancelación con la **misma llave** | 200, con un cuerpo **idéntico** al primero |
| 4 | Cancelar con una **llave nueva** una order ya cancelada, o una ya vencida (`canceled / expired`) | 409 `order_already_canceled` |
| 5 | Usar en **otra order** una llave ya usada | 409 `idempotency_key_already_used`; la otra order no cambia |
| 6 | Usar para **cancelar** la llave con que se **creó** esa misma order | 409 `idempotency_key_already_used`: la llave vale para toda la cuenta, no por endpoint |
| 7 | Usar en otra order una llave que antes recibió 409 `cannot_cancel_order`, 409 `order_already_canceled` o 400 `invalid_path_param` | 200, cancela: **los errores no quedan guardados** con la llave |
| 8 | Dos cancelaciones simultáneas de la misma order, con la misma llave o con llaves distintas (3 veces) | Una da 200 y la otra 423 `resource_locked`; la order queda cancelada una sola vez |
| 9 | Reenviar la llave que recibió el 423 | 409 `order_already_canceled`: el 423 tampoco queda guardado |
| 10 | Cancelar una order pagada (`processed / accredited`), dos veces con la misma llave | 409 `cannot_cancel_order` las dos veces; la order no cambia |
| 11 | Una llave que no es UUID | Aceptada |
| 12 | Order de 2 h pagada con OTHE | `action_required / waiting_retry`; transacción `failed / rejected_by_issuer` |
| 13 | Cancelar esa order | 200 → order `canceled / canceled`; transacción `canceled / canceled_transaction` |
| 14 | Abrir de nuevo su enlace | "No se puede continuar con este pago" |
| 15 | Pagar con APRO desde la pestaña que ya estaba abierta antes de cancelar | Bloqueado: "Lo que querías pagar ya no se encuentra disponible"; ninguna transacción nueva |
| 16 | `expiration_time` de 30 s y de 1 min | Aceptados; la order pasa a `canceled / expired` entre 2,3 y 3 min después de vencer |
| 17 | Consultar la Order 3 de V1, rechazada y después aprobada (2026-11-21) | Order `processed / accredited` con `total_amount` y `total_paid_amount` de 98.000. La transacción rechazada trae `amount`, pero **no** `paid_amount`; la aprobada (`processed / accredited`) trae los dos. Las otras dos orders aprobadas consultadas tenían una sola transacción `processed` |

**Cruce entre la documentación y lo observado.**

| Tema | Lo que dice la documentación (consultada el 2026-11-22) | Lo observado | Lo que usa este ADR |
|---|---|---|---|
| Detalle de una order recién creada | Las dos tablas "Estado de la order" (Checkout Pro y Checkout API) dicen `created / created` | `created` sin detalle (#1) | `created` sin detalle, o `created / created`: **sin cambio** (D.4). Lo documentado no se descarta, por si Mercado Pago lo corrige |
| Cómo queda una order vencida | Checkout API: `canceled / expired` (y `failed / expired`). Checkout Pro: solo `canceled / canceled`, *"cancelada o expiró"* | `canceled / expired` (#16 y la prueba del 2026-11-12) | Lo observado: `canceled / expired` → `EXPIRED`. Una cancelación nuestra deja `canceled / canceled` (#2) |
| `canceled_transaction` | Solo en el ejemplo de respuesta de "Cancelar order", como detalle de la order y de la transacción. No está en ninguna tabla | Solo en la **transacción** (#13); la order queda `canceled / canceled` | La order manda (D.4); el detalle de la transacción no se traduce |
| Para qué sirve la llave | *"repetir solicitudes de manera segura"*; *"Para garantizar que cada solicitud sea única… Sugerimos el uso de un UUID V4 o strings aleatorias"*; de 1 a 128 caracteres | Repite solo el 200 (#3); no guarda los errores (#7 y #9); acepta llaves que no son UUID (#11) | Llave nueva en cada llamada (A.13) |
| `idempotency_key_already_used` | Está en "Cancelar order" de Orders genérica y en "Crear order"; **no** en "Cancelar order" de Checkout Pro. *"ya fue utilizado… vuelve a intentar… enviando un nuevo valor"* | Solo con la misma llave en **otra** petición, incluso de otro endpoint (#5 y #6); repetir la misma petición no lo da (#3) | Un prefijo propio en la llave, y una llave nueva en cada llamada |
| `resource_locked` (423) | Solo en "Crear order": *"Clave de idempotencia bloqueada"* | También al cancelar, incluso con llaves distintas: Mercado Pago bloquea la order mientras la procesa (#8); no queda guardado (#9) | Un 423 es un resultado sin confirmar: se vuelve a consultar (A.13) |
| Qué se puede cancelar | Solo `created` o `action_required` | `created` (#2) y `action_required / waiting_retry` (#13) sí; `processed` no (#10) | Cancelar nunca toca un pago aprobado |
| Pagar una order cancelada | No se documenta | Bloqueado, incluso desde una pestaña abierta antes (#15) | La cancelación de A.21 y P13 cierra el cobro de verdad |
| Montos de las transacciones | Solo en ejemplos (`amount`, `paid_amount`) | `paid_amount` solo en la aprobada (#17) | Lo cobrado se mide con `paid_amount` (A.22) |
| Cuánto tiempo se guarda una llave | No documentado; no existe una guía de idempotencia (las direcciones probadas dan 404) | Sin comprobar | Ninguna regla depende de esto |

**Qué cambia en este ADR por estas comprobaciones.**
- **D.4:** una order `created` sin detalle cuenta como "sin cambio".
- **A.13 y P13:** la cancelación usa una llave nueva en cada llamada. Las comprobaciones mostraron que la llave fija también era segura (#3 y #7), pero depende de que los errores no se guarden, algo que no está documentado. La documentación sugiere UUID o un texto aleatorio.
- **Se cierran V2b, V6 y V7.** Sigue sin comprobar cuánto tiempo guarda Mercado Pago una llave.
- Las respuestas de la cancelación (#2, #4, #8 y #10) son la base para decidir qué devuelve la cancelación en el adaptador.

## Relación con otros ADR (reconciliación pendiente)
Este borrador no modifica los ADR anteriores. Cuando se apruebe, cada uno recibirá una línea de estado que remita al 0016, y los puntos de abajo quedarán reconciliados según las decisiones pendientes.

| ADR y punto | Qué cambia o choca | Depende de |
|---|---|---|
| 0003, estados | Falta `REFUNDED`. `FAILED` queda con un solo sentido, no se pudo crear el cobro, más un motivo (P5). No hace falta un estado para el resultado desconocido (P6, D.3) | A.4, P5, P6 |
| 0003, bosquejo del puerto (`parseWebhook(RawWebhook)`) | No se usa: la firma la comprueba la recepción, con un verificador por pasarela en `infra`, y la capa de aplicación solo recibe "pasarela + referencia" (F, "El paso 4", decisión 1) | D.4 |
| 0003, bosquejo del puerto (`fetchStatus` devuelve `PaymentStatus`) | Devolvería nuestro estado. La traducción no es uno a uno (D.1), depende de los dos niveles y de las transacciones (A.18, A.19, A.22) | — |
| 0003, ciclo de estados (`PENDING`, `PAID`, `FAILED`, `EXPIRED`, `CANCELLED`) | Un intento cerrado puede pasar a `PAID` con una aprobación verificada (A.21) | A.21 |
| 0009, precisiones del módulo `payment` ("un pago en un estado final no cambia nunca") | **Reconciliado el 2026-11-15** con una precisión en el 0009: las excepciones son `PAID → REFUNDED` (A.4) y la aprobación verificada de un intento cerrado (A.21). La lista vive en `domain`; cuándo se aplica, en `application` | A.4, A.21 |
| 0012, punto 1.6 ("se deshace todo: se libera el cupo y se cancela el pedido") | Choca con C2, que no cancela el pedido, y con A.8, que permite reintentar sobre el mismo pedido | A.2, A.8, A.12 |
| 0012, punto 9 | Hay que documentar C2, los dos vencimientos y lo que hace el job al vencer la retención. "`EXPIRED` cuando el proveedor confirma que ya no se puede pagar": `failed / expired` se interpreta como esa confirmación por una regla operativa, no documental | A.2, A.12 a A.15, A.18, P20 |
| 0012, punto 10 | La regla central de los avisos está en D.4; hay que documentar `PENDING_PAYMENT_NO_SLOT`. Se extiende a las aprobaciones de intentos cerrados (A.21); `PAID_WITHOUT_SLOT` sigue significando que el cupo ya se había liberado (D.10) | A.2, A.3, A.21, D.4, D.10 |
| 0012, punto 11 (avisos al cliente) | El mecanismo no existe en los PR de pagos | P11 |
| 0013, punto 5 y consecuencias ("se libera el cupo apenas el proveedor rechaza o vence") | Deja de ser cierto: tras un rechazo, la franja sigue reservada hasta que vence la retención (A.8 y A.10). Además, un rechazo de una transacción ni siquiera cierra el intento (A.8, A.19, A.20) | A.8, A.10, A.19, A.20 |
| 0013, punto 5 y fuentes (`in_process` "hasta 2 días hábiles"; un pendiente "se cancela a los 30 días") | Son datos de Payments API, no de Checkout Pro vía Orders. No se usan como garantía (A.17, P20) | A.17, P20 |
| 0013, pendiente ("qué pasa si el cliente intenta pagar después de `expiration_date_to`") | Respondido en parte: el enlace de una order `created` deja de funcionar al vencer (V2); una order en `waiting_retry` pasa a `failed / expired` (V1). Lo demás queda en P20 | V1, V2, P20 |
| 0014, punto 3 | "Reintentar crea un pedido nuevo" choca con A.8; "si el pago se rechaza o vence, el pedido se cancela" choca con A.10, A.12, A.19 y A.20. "Un pedido nunca tiene dos pagos activos" se mantiene: "activo" significa `PENDING`, porque no hay estado para el resultado desconocido (P6) | A.8, A.10, A.12, A.19, A.20, P6 |
| 0014, punto 4, tipo 1 ("el pago queda rechazado, el pedido cancelado y el lugar devuelto") | Un rechazo no cancela el pedido (A.10, A.19, A.20). Las salidas de un pedido son las de C | A.10, A.19, A.20, C |
| 0014, punto 4 ("dos operaciones"; "los PR de pagos no necesitan la bandeja de salida"; "sin ciclos") | Pedidos necesita más operaciones para pagos: confirmar, pasar a sin franja, `PAID_WITHOUT_SLOT`, cancelar y registrar un pago sin transición (D.10); los avisos; el dueño del job | D.10, P11, P12 |
| 0014, punto 5 ("si no está pendiente, se ignora") | Lo reemplaza D.4: no se ignoran los reembolsos ni las aprobaciones de intentos cerrados (A.21) | A.4, A.21, D.4 |
| 0014, precisión del 2026-11-12, paso 3 ("marcar el intento `FAILED` si algo falló") | Se mantiene, también ante un tiempo agotado (P6, D.3); falta guardar el motivo (P5). Un `FAILED` con referencia puede aprobarse después (A.21) | D.3, A.21, P5, P6 |
| 0014, precisión del 2026-11-12 ("cambiar de opción con un pago en curso responde 409… esperar a que venza"; "eso llega con el PR 2") | El 409 se mantiene hasta el PR 2b, no el PR 2 (P13). Con `waiting_retry`, el cliente vuelve al mismo checkout, pero solo puede usar otra tarjeta, no otro medio (A.8, A.23) | A.8, A.23, P13 |

## Consecuencias
- **A favor:**
  - Un solo lugar describe cómo cambian un pago y un pedido, y qué no puede pasar: un estado final que se reabre, una franja liberada de un pedido confirmado, un aviso repetido que repite efectos.
  - El pago en revisión ya no obliga a cancelar ni a retener la franja indefinidamente.
  - El estado del proveedor queda visible sin multiplicar los estados internos.
- **En contra:**
  - Un estado más en el pedido y otro en el pago, cada uno con su migración.
  - Hay que cambiar código del PR 1b (D.7 y D.8) antes de construir el aviso.
  - Varias secciones quedan condicionadas hasta resolver las cuestiones pendientes y las comprobaciones en el sandbox.
  - La florista asume a mano los pagos sin franja, los reembolsos y las compras duplicadas.
- **Por las reglas provisionales sobre `failed` (2026-11-14):**
  - *A favor:* V1 deja de bloquear la implementación sin afirmar nada que no sepamos; lo desconocido sigue sin liberar la franja; ninguna franja queda retenida indefinidamente por `waiting_retry`; el dinero que llega siempre queda registrado.
  - *En contra:* tres reglas provisionales (A.18, A.20 y la parte provisional de A.16) que habrá que revisar cuando responda Mercado Pago; pedidos sin franja que no se cierran solos (A.20); una aprobación tardía de un intento cerrado solo se ve si llega un aviso; más casos a mano para la florista (duplicados, aprobaciones sobre pedidos cancelados y alertas).

## Fuentes
- Mercado Pago, "Estado de la order" (Checkout Pro vía Orders API), consultada el 2026-11-12: https://www.mercadopago.com.co/developers/es/docs/checkout-pro-orders/payment-management/status/order-status
- Mercado Pago, "Webhooks" (avisos de Orders), consultada el 2026-11-12 y el 2026-11-15 (respuesta 200 o 201 en 22 segundos; reintentos cada 15 minutos): https://www.mercadopago.com.co/developers/es/docs/checkout-pro-orders/resources/notifications/webhooks
- Pruebas en el sandbox del 2026-11-12: un pago aprobado quedó `processed / accredited`; un cobro sin pagar dejó de abrirse a los 15 minutos y la API informó `canceled / expired` unos 2,5 minutos después.
- Mercado Pago, "Estado de la order" (Checkout API vía Orders), solo como referencia de otra integración: https://www.mercadopago.com.co/developers/es/docs/checkout-api-orders/payment-management/status/order-status
- Mercado Pago, referencia "Cancelar order": https://www.mercadopago.com.co/developers/es/reference/orders/online-payments/cancel-order/post
- Wompi, "Reintento de pago": https://docs.wompi.co/docs/colombia/reintento-de-pago/
- Pruebas en el sandbox del 2026-11-13 y del 2026-11-14 (V1).
- Mercado Pago, referencia "Cancelar order" de Checkout Pro, consultada el 2026-11-22 (el texto completo de `X-Idempotency-Key` se leyó en el navegador, porque está detrás de "Ver más"): https://www.mercadopago.com.co/developers/es/reference/online-payments/checkout-pro/cancel-order/post
- Mercado Pago, referencias "Crear order" y "Obtener order por ID" de Checkout Pro, y "Estado de la order" de Checkout Pro y de Checkout API, consultadas el 2026-11-22: https://www.mercadopago.com.co/developers/es/reference/online-payments/checkout-pro/create-order/post y https://www.mercadopago.com.co/developers/es/reference/online-payments/checkout-pro/get-order/get
- Mercado Pago, "Tarjetas de prueba" de Checkout Pro, consultada el 2026-11-22: https://www.mercadopago.com.co/developers/es/docs/checkout-pro/integration-test/test-cards
- Pruebas en el sandbox del 2026-11-21 y del 2026-11-22 (H, "Comprobaciones del 2026-11-21 y del 2026-11-22").
