# OpenChamber Island

Provider de [Essentials](https://github.com/sameerasw/essentials) para ver y responder sesiones de OpenChamber en Android 11 o posterior. Usa una celda compacta y deja que Essentials distribuya el espacio entre la cámara, la música y los demás indicadores.

<img src="docs/images/compact.png" width="350" alt="Sesiones activas, solicitud pendiente y resultado en la isla compacta">
<img src="docs/images/permission.png" width="350" alt="Permiso con máquina, proyecto, modelo, contexto y comando completo antes de permitirlo o rechazarlo">

## Conectar

1. Instalá Essentials y el APK de OpenChamber Island. La vista previa funciona sin conexión y sus botones son simulados.
2. Ingresá la dirección del hub con el protocolo y el puerto, por ejemplo `http://192.168.1.20:4097` en casa o `https://hub.example.com` en Internet. Usá la IP de la máquina que corre OpenChamber: `localhost` apunta al teléfono. Ingresá la contraseña de OpenChamber o un client token `oc_client_…`. La app intercambia la contraseña por un token en `/auth/session` y guarda la URL y el token cifrados con Android Keystore.
3. Tocá **Abrir Essentials**. Activá **Island** y, en **Island apps**, autorizá **OpenChamber Island**. Essentials comprueba la firma en cada conexión. Si ya personalizaste el orden, podés mover el provider en **Re-order**.
4. Tocá la isla para ver las sesiones. La mano indica decisiones pendientes. Podés permitir una vez o rechazar un comando `bash` corto de una sola línea y responder preguntas desde la isla. Para usar **Abrir en OpenChamber**, instalá la app oficial y conectala al mismo hub.

La línea muestra el proyecto. Al expandir, vas a ver el título de la sesión, el proyecto y la máquina si el hub los informa. Las conversaciones sin proyecto de OpenChamber aparecen como **Chats**. Si falta el título, la isla usa el proyecto o el nombre de OpenChamber. En listas largas, la isla divide las sesiones en pestañas (**Activas** y **Recientes**) y páginas con **Anterior** y **Siguiente** abajo; si una pantalla sin paginar o una fuente muy grande igual desborda, aparecen las flechas de desplazamiento a la derecha. En Essentials 23.1, deslizar hacia la cámara cierra la isla.

Antes de compartir pantalla, activá **Modo privado** en OpenChamber Island. La isla y Brief muestran solo estados y contadores. Para ver los detalles o responder, desactivalo en la misma pantalla. La preferencia se conserva aunque desconectes el hub y solo afecta a este provider.

## Responder preguntas

En una pregunta simple de dos a cinco opciones, **tocar una opción envía la respuesta**. Si admite texto libre, tocá **Otra respuesta**, escribí en la isla y tocá **Enviar**.

En formularios con varias preguntas, usá **Siguiente** y **Anterior** para revisar el borrador. Podés elegir varias opciones, escribir texto o números y responder **Sí** o **No**. El editor muestra los valores iniciales y los límites de cada campo. **Enviar** se habilita en la última pregunta cuando la respuesta es válida. El borrador queda en memoria mientras seguís en el editor.

También podés responder preguntas de workflows con o sin sesión, preguntas del resumen de un lead, páginas de OpenChamber pendientes o diferidas y tarjetas interactivas del último mensaje. En un workflow podés enviar solo una nota. En las tarjetas con varias decisiones podés dejar algunas sin responder. Las respuestas a tarjetas del chat y a leads reanudan la sesión con las decisiones elegidas.

La isla interpreta `Choice`, `Input` y `Button` en diseños sencillos de OpenUI. En páginas HTML o con controles incompatibles, podés abrir la página completa en OpenChamber o enviar solo una nota. **Enviar la nota responde la página**. La isla no ejecuta HTML ni scripts. Los secretos, los formularios condicionales y las solicitudes que no se puedan identificar se revisan en OpenChamber. **Abrir en OpenChamber** no envía el borrador.

## Brief y Focus

En **Brief**, tocá la tarjeta de OpenChamber para ver las sesiones y responder. Tocá la chincheta de una sesión activa o reciente para fijarla. Seguirá arriba aunque termine, incluso después de bloquear el teléfono. Tocá la misma chincheta para soltarla o elegí otra sesión. Deslizá hacia la derecha para volver a Brief.

En la parte superior de la lista tenés dos acciones:

- **Focus**: elegí una sesión o un proyecto para filtrar la actividad, los resultados, los avisos y el resumen al desbloquear, o activá **Silenciar 30 min** para pausar avisos no urgentes sin ocultar permisos ni preguntas. El filtro se conserva al bloquear. Tocá **Quitar Focus** para volver a ver todo.
- **Cuotas**: consultá el porcentaje disponible o el saldo de cada proveedor agrupado por máquina (el hub y las máquinas conectadas) y, si existe, el próximo reinicio en la hora del teléfono. Tocá **Actualizar** para volver a consultarlas y **Ver sesiones** para regresar.

<img src="docs/images/brief.png" width="350" alt="Tarjeta de OpenChamber en Brief con la sesión «Revisar el login» fijada">
<img src="docs/images/quotas.png" width="350" alt="Porcentajes restantes de OpenAI y Anthropic y fechas de reinicio de los límites de cinco horas y siete días">

Brief muestra si el hub está conectado o si hay un problema de acceso. **Desconectar** borra el acceso guardado en Android. Para invalidar el token también en el servidor, revocá el cliente en OpenChamber. Si el token vence, desconectá y volvé a conectar.

## Sesiones y resultados

En **Ver sesiones** podés seguir el comando o archivo en uso y el tiempo transcurrido del turno. Cuando hay tanto actividad en curso como historial, la lista se separa en pestañas **Activas** y **Recientes** con paginación abajo (**Anterior** / **Siguiente**) para aprovechar todo el ancho sin cortar filas. Las sesiones con solicitudes pendientes, fallos o alertas aparecen arriba de las demás. Junto al nombre de cada máquina remota se muestra su estado en el hub (slots libres, sin conexión con última vez vista, acceso rechazado o actualización pendiente); cuando el hub no puede escuchar una máquina, las acciones sobre sus sesiones quedan bloqueadas hasta que vuelva. El proyecto, la máquina, el modelo y el porcentaje de contexto se agrupan en una línea compacta; la actividad en vivo aparece solo cuando hay una herramienta activa, reintento o alerta. El porcentaje de contexto usa los tokens del último paso medido y la capacidad del modelo en ese proyecto. Si falta alguno de esos datos, se omite el porcentaje.

Tocá el contador de agentes debajo de la sesión principal para ver los subagentes activos y los que terminaron en ese turno. Si la sesión principal queda en reposo, podés seguir viendo sus agentes activos. Las solicitudes pendientes se muestran aunque el grupo esté cerrado. Los subagentes y sesiones hijas (`operator-child` y `workflow-agent`) reportan a su sesión padre y no generan avisos propios en la isla, **Recientes** ni en el resumen al desbloquear.

Los permisos retenidos por la red de seguridad de OpenChamber explican el motivo en amarillo (por ejemplo, eliminación de datos o historial de git) y se derivan a OpenChamber sin aprobación rápida. Los workflows que esperan aprobación aparecen como decisión pendiente con **Aprobar** y **Rechazar**; mientras corren muestran su fase y progreso de agentes debajo de las sesiones, y avisan al finalizar o fallar.

El triángulo amarillo indica cinco minutos sin actividad observada, un comando `bash` o `shell` que lleva diez minutos en ejecución o la misma herramienta fallando tres o más veces seguidas en el turno. El aviso es orientativo. Tocá el título para abrir el chat. Para dejar una instrucción pendiente mientras un turno corre, tocá el ícono de **Encolar** junto a **Detener** (se entrega con `delivery: "queue"` al terminar el turno). Para interrumpir el turno, tocá el cuadrado rojo, revisá la sesión, el proyecto y la máquina, y confirmá con **Detener**. Los cambios hechos hasta ese momento se conservan. El contador, los avisos, **Encolar** y **Detener** requieren que el hub informe el inicio del turno. Las decisiones pendientes tienen prioridad.

También aparecen avisos breves ante cambios de cuenta o modelo por límite, fallos de tareas programadas y novedades de pull requests enlazados. Desde la pantalla de configuración podés activar o desactivar cada categoría de aviso y **Silenciar 30 min**.

Al desbloquear, una sola tarjeta agrupa las sesiones que terminaron y las solicitudes que siguen pendientes. El aviso de sesiones finalizadas dura 20 segundos en la isla compacta. Después podés consultar el resumen en Brief. Tocá una fila para revisar el resultado en OpenChamber o responder desde la isla. **Cerrar resumen** descarta la tarjeta.

Los leads muestran sus respuestas al usuario como **Actualización de lead** (en azul) en vez de **Listo**, y sus turnos autónomos quedan en silencio salvo que fallen o abran una pregunta nueva. Tampoco aparecen en **Recientes** ni en el resumen al desbloquear.

**Recientes** guarda en memoria el último aviso de éxito, actualización o error de hasta diez sesiones. Tocá uno para leer la vista previa. Si aparece el total de archivos y líneas, tocalo para ver las rutas y el detalle por archivo.

En un resultado con sesión, directorio e ID de mensaje, tocá **Respuesta rápida**. Escribí una instrucción de hasta 500 caracteres o elegí una sugerencia contextual (por ejemplo, **Hacer commit** / **Correr pruebas** / **Revisar cambios** si hubo cambios en archivos, **Arreglar pruebas** / **Diagnosticar** / **Reintentar** si fallaron pruebas, o **Resumir** / **Próximos pasos** / **Continuar** sin cambios; en actualizaciones de lead no fallidas no se muestran atajos). Solo **Enviar** inicia un turno nuevo. Si el resultado cambió o no se pudo confirmar el envío, revisá la sesión en OpenChamber.

<img src="docs/images/sessions.png" width="350" alt="Lista de Brief con Focus, Cuotas, sesión fijada y contador de agentes">
<img src="docs/images/agents.png" width="350" alt="Grupo expandido con un agente finalizado, otro activo y las flechas de desplazamiento a la derecha">
<img src="docs/images/recap.png" width="350" alt="Resumen al desbloquear con un permiso pendiente, una sesión completada y otra con error">
<img src="docs/images/reply.png" width="350" alt="Instrucción editable para reintentar el último paso antes de enviarla">
<img src="docs/images/changes.png" width="350" alt="Resultado con líneas agregadas y eliminadas por archivo">

## HTTP en red local

Desde la 0.1.1, **Conectar por HTTP** acepta IP privadas, loopback, IPv6 local y direcciones `100.64.0.0/10` como las de Tailscale. También admite nombres cortos y los sufijos `.local`, `.lan`, `.home.arpa` y `.ts.net` cuando resuelven a una IP permitida. El cliente comprueba las IP al abrir cada conexión HTTP y omite los proxies del sistema para ese tráfico.

**HTTP transmite las credenciales y el contenido sin cifrar y no verifica la identidad del hub.** Al desbloquear, la app puede reconectarse a la misma IP en otra red. Preferí HTTPS o una VPN de confianza. Si usás una IP de la LAN, desconectá el hub antes de cambiar a una red que no controlás.

## LAN, Tailscale y Relay privado

Si ya conectaste la isla por la LAN, instalá el APK nuevo encima de la versión anterior. No hace falta desconectar el hub.

1. Con el hub accesible por la LAN y el modo privado apagado, tocá **Agregar Tailscale**. La primera vez, la app necesita leer el `serverId` del hub desde su dirección principal.
2. Revisá la dirección que anuncia OpenChamber o ingresá la URL del mismo hub, por ejemplo `http://100.64.0.1:4097` o `https://hub.ejemplo.ts.net`. Se admiten IP de Tailscale IPv4 e IPv6 y nombres `.ts.net`. Si la principal usa HTTPS, la segunda también debe usarlo. Para verificar una dirección manual, activá Tailscale en el teléfono.
3. Tocá **Guardar** o **Guardar con HTTP**. Fuera de casa, mantené Tailscale activo y permití que OpenChamber Island use la VPN. La configuración muestra la ruta activa. Para quitarla, abrí **Configurar Tailscale**, borrá la dirección y tocá **Quitar**.
4. Si el hub tiene **Private Relay** activado en OpenChamber, la app lo detecta al conectar o desde **Activar Relay privado** y guarda la URL del relay, el `serverId` y la clave pública P-256 del host cifrados en Android Keystore. El tráfico sobre Relay usa cifrado de extremo a extremo (ECDH P-256, HKDF-SHA-256 y AES-256-GCM) con verificación estricta de contador por trama y multiplexa HTTP, el stream SSE y el WebSocket en vivo.

Al conectar, cambiar de red o recuperar el stream, la isla consulta `/health` sin credenciales. Prefiere la LAN, prueba Tailscale si está configurado y, si ninguna responde, abre el túnel cifrado por Relay. Solo usa el token en la ruta seleccionada. Las direcciones, el identificador y los datos del Relay se guardan cifrados junto al token. El identificador ayuda a distinguir máquinas que usan la misma IP privada, pero es público y no sustituye la autenticación de HTTPS.

El cambio de ruta cancela las lecturas y cierra cualquier túnel Relay anterior. Se mantiene un solo SSE sin sondeos periódicos ni reenvío automático de acciones. Si el hub rechaza el token, revisá el acceso. Sin rutas remotas, la conexión sigue funcionando sin exigir `/health`.

## Alcance de la v0

- Un hub incluye sus máquinas (en LAN, Tailscale o Relay cifrado). No hay conexión separada por máquina, headers de proxy ni redirecciones.
- Mientras Essentials mantiene el provider vinculado y el teléfono está desbloqueado, `/api/notifications/stream` avisa de cambios. Al conectar, recibir eventos o abrir la isla, se consulta `/api/sessions/status`. La app de configuración muestra una consulta puntual con **Actualizar**.
- La lista expandida abre un WebSocket global solo mientras muestra sesiones en curso. Al abrirla, consulta el último mensaje de hasta seis sesiones para identificar herramientas que ya estaban en ejecución. El contador se actualiza en el teléfono. Si falta la actividad detallada, podés tocar **Actualizar**.
- Al bloquear, apagar la pantalla o perder el host, se cierran las conexiones y se borra **Recientes**. Se guardan la hora de bloqueo, el ID de la sesión fijada y la selección de Focus (ID de sesión o SHA-256 del directorio completo, incluida la máquina). **Desconectar** borra esos datos. No hay polling periódico ni foreground service. Las notificaciones con la pantalla apagada dependen de la app oficial y su configuración de push.
- Al desbloquear, además de recuperar el estado activo, se consultan hasta 200 sesiones recientes. Se incluye el último turno por sesión si el hub informa su resultado y `time.idle` dentro del intervalo. Para los leads con resultado exitoso se inspeccionan hasta 200 mensajes descendentes del turno (igual que al recibir un aviso en vivo) para distinguir respuestas al usuario de turnos autónomos y omitir estos últimos. Puede faltar actividad si una máquina no responde o si hubo varios turnos en la misma sesión.
- Al llegar al umbral del aviso amarillo, la isla comprueba las marcas de tiempo del último mensaje y sus herramientas. También usa la actividad en vivo mientras la lista está abierta. Fuera de ella, los avisos dependen de los datos que conserva el hub y se vuelven a comprobar al abrir.
- Al reconectar, abrir la isla o recibir avisos de preguntas o de fin de turno, se consultan las páginas diferidas y hasta 200 sesiones recientes. Los workflows independientes se buscan por aviso y en hasta 100 directorios locales. Para recuperar tarjetas sin aviso se revisan los dos últimos mensajes de hasta tres sesiones en reposo con resultado exitoso. Si el hub no emite un aviso, tocá **Actualizar**.
- La isla excluye sesiones archivadas o eliminadas. Las páginas diferidas y las preguntas de leads se cuentan mientras la sesión figure en el estado actual del hub y el trabajo siga sin marcarse como terminado. Una página diferida puede seguir pendiente en reposo: la isla verifica que siga abierta y busca la llamada original en los últimos 200 mensajes. Si no puede verificarla, revisala en OpenChamber. El filtro no modifica las páginas del hub.
- Un permiso o una pregunta puede cambiar sin aviso. Antes de responder se verifican la sesión o el workflow, el directorio, la solicitud completa y la conexión. Si el estado está incompleto o cambió, se cancela el envío. Las tarjetas de chat requieren que el último turno siga en reposo y termine en el mismo mensaje. Para los leads se registran las revisiones respondidas antes de entregar el mensaje y se intenta revertir ese registro si falla la entrega. Estas operaciones no son atómicas. Ante un error, revisá la sesión en OpenChamber.
- **Detener** vuelve a consultar la sesión, el directorio, el estado y el inicio del turno antes de enviar `interrupt`. Si cambiaron o hay una solicitud pendiente, incluso una que la isla no reconoce, cancela el envío. La API interrumpe por sesión: un cambio de turno entre la última consulta y el POST sigue siendo posible. La app no reintenta el envío.
- **Respuesta rápida** verifica la sesión, el directorio, el estado `idle`, la ausencia de solicitudes y los dos últimos mensajes (`idle` seguido del `assistant` del aviso en orden descendente). Si falta algún dato, cancela el envío. El POST a `/api/session/{id}/prompt` tampoco es atómico con la verificación y no se reintenta automáticamente.
- Los avisos dependen de lo que emita el hub. El último resultado ocupa la celda durante 20 segundos. Al abrirlo, la isla pide el mensaje original si el aviso incluye su ID. Solo recupera saltos de línea si el texto coincide y respeta el recorte del aviso.
- La isla consulta los cambios al abrir el resultado. Busca el mensaje y su prompt en hasta 200 mensajes, sin cruzar el inicio del turno. Si no puede asociarlos, omite el resumen. Por HTTP, los eventos, mensajes y diffs también viajan sin cifrar.
- Para agrupar agentes y recuperar el estado de una sesión fijada, la lista consulta hasta 200 sesiones recientes. Los agentes sin padre identificable se muestran por separado.
- El catálogo de modelos se consulta al expandir, por directorio. Las cuotas se consultan solo al abrir **Cuotas** en Brief o actualizar esa página, con hasta tres consultas simultáneas. Si un proveedor tarda más de 1,5 segundos o falla, los demás siguen disponibles.

## Compilar

Con Android SDK 37, `ANDROID_HOME` y JDK 25:

```sh
./gradlew :app:test :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleRelease
```

Los APK quedan en `app/build/outputs/apk/`. Debug y release aplican las mismas reglas de red. Release se firma si existen `~/.android/openchamber-island/release.p12` (alias `island`) y `storepass` en esa carpeta. Conservá ambos archivos privados y respaldados para actualizar sin cambiar la firma. Sin ellos se genera un APK release sin firmar.

`vendor/essentials` contiene las fuentes de `island-sdk` e `island-sdk-compose` y las reglas de R8 de [Essentials 9917a4e](https://github.com/sameerasw/essentials/tree/9917a4e07d99f36959a194caee38ca9053889ab1). La [licencia MIT](app/src/main/assets/essentials-LICENSE.txt) también se incluye en el APK.

## Verificación

Capturas de Android 17 arm64 con Essentials 23.1 y un hub de prueba. En el emulador se probaron las actualizaciones 0.1.3 → 0.2.0 → 0.2.1 → 0.3.0, la actividad de dos máquinas, el contador, Recientes, los cambios por archivo, Detener con un turno vigente y otro obsoleto, los permisos y las preguntas.

En 0.3.0 se verificaron los cambios de modelo y contexto en vivo, las cuotas con un proveedor caído y su recuperación, la sesión fijada al terminar y al desbloquear, ambos avisos amarillos y el resumen con y sin solicitudes pendientes. Al apagar la pantalla se cerraron el SSE y el WebSocket. Al desbloquear volvió solo el SSE.

La actualización 0.3.0 → 0.4.0 conservó la conexión, la autorización y la sesión fijada. Se probaron el teclado en la isla, el doble toque en **Enviar** (un POST), un cambio de turno desde otro cliente (cero POST), los agentes con el padre en reposo, Focus con un permiso externo, el modo privado, las cuotas, la reconexión y las flechas con fuente al 200 %.

En la actualización 0.4.0 → 0.4.1 se conservaron el acceso y la autorización de Essentials. Con dos direcciones de un hub de prueba se verificaron el cambio de Wi‑Fi a LTE y de vuelta, la pérdida de la LAN con la isla abierta, un permiso por la segunda dirección y el rechazo de un `serverId` distinto sin enviar el token. Se mantuvo un solo SSE y se cerraron el SSE y el WebSocket al bloquear. La segunda dirección se simuló dentro de `android-qa`; queda probar el túnel real en el Pixel.

La actualización 0.4.1 → 0.5.0 conservó la conexión y la autorización. En la isla de Essentials se probaron la respuesta directa y la personalizada, un formulario con selección múltiple, entero y booleano, la validación de límites, el doble toque y una solicitud retirada sin aviso. También se verificaron workflows con y sin sesión, una pregunta de lead, páginas inmediatas y diferidas, dos decisiones en una tarjeta y la recuperación de una tarjeta al desbloquear. El SSE pasó de uno a cero al apagar la pantalla y volvió a uno al desbloquear.

En la actualización 0.5.0 → 0.5.1, seis páginas de sesiones eliminadas y archivadas dejaron de contar como pendientes. Se comprobaron los nombres de sesión, proyecto y máquina con el detalle de sesión caído, el bloqueo de una respuesta tras archivar sin aviso y el envío de una página diferida vigente al desbloquear.

En la actualización 0.5.1 → 0.6.0 (release firmado con R8) en `android-qa` con Essentials 23.1 se conservaron la conexión en Keystore y la autorización de Essentials (`BD:31:7D:AB:E2:2B:15:1B`). En la isla real se verificaron los turnos autónomos silenciosos de leads y las respuestas al usuario como **Actualización de lead** en azul (también en **Recientes** y en el resumen al desbloquear, sin el lead autónomo), los controles de configuración (**Silenciar 30 min**, 4 toggles de notificaciones, Tailscale y Relay privado), el motivo de retención por seguridad (`Retenido por seguridad: elimina datos`) sin aprobación rápida, la aprobación de workflows (`POST /api/openchamber/workflows/wf_1/approve`) y los workflows en ejecución (fase y agentes), las cuotas por máquina (`aurora` y `SV5` vía `/nodes/<id>@settings`), el estado de máquina sin conexión con bloqueo de acciones, la supresión de avisos de sesiones hijas (`operator-child`), el encolado de mensajes durante un turno activo (`delivery: "queue"`), los avisos de cambio de modelo por failover, los atajos contextuales de **Respuesta rápida** con diff y el ciclo SSE `1 → 0 → 1` al apagar y desbloquear la pantalla. El cifrado y multiplexado del Relay (HTTP, SSE y WebSocket) quedó cubierto con pruebas sintéticas de extremo a extremo.

En 0.6.1 se verificaron en `android-qa` (Android 17 arm64, `1344×2992 @ 480 dpi`) con Essentials 23.1 la altura dinámica (hasta 520 dp en listas y 480 dp en formularios), las filas compactas con el porcentaje de contexto fijo a la derecha debajo del tiempo, las pestañas **Activas** y **Recientes**, la expansión del grupo de agentes sin cortar filas y la paginación inferior (**Anterior** / **Siguiente**) en ambas pestañas sin botones laterales de desplazamiento, además de 78 pruebas unitarias.

Falta probar el Relay y el resto de las novedades contra un hub real en red móvil, medir el consumo en reposo y verificar Doze y la convivencia con Duo y Apple Music en hardware.
