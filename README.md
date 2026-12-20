# OpenChamber Island

Provider de [Essentials](https://github.com/sameerasw/essentials) para ver y responder sesiones de OpenChamber en Android 11 o posterior. Usa una celda compacta y deja que Essentials distribuya el espacio entre la cámara, la música y los demás indicadores.

<img src="docs/images/compact.png" width="350" alt="Sesiones activas, solicitud pendiente y resultado en la isla compacta">
<img src="docs/images/permission.png" width="350" alt="Permiso con máquina, proyecto, modelo, contexto y comando completo antes de permitirlo o rechazarlo">

## Conectar

1. Instalá Essentials y el APK de OpenChamber Island. La vista previa funciona sin conexión y sus botones son simulados.
2. Ingresá la dirección del hub con el protocolo y el puerto, por ejemplo `http://192.168.1.20:4097` en casa o `https://hub.example.com` en Internet. Usá la IP de la máquina que corre OpenChamber: `localhost` apunta al teléfono. Ingresá la contraseña de OpenChamber o un client token `oc_client_…`. La app intercambia la contraseña por un token en `/auth/session` y guarda la URL y el token cifrados con Android Keystore.
3. Tocá **Abrir Essentials**. Activá **Island** y, en **Island apps**, autorizá **OpenChamber Island**. Essentials comprueba la firma en cada conexión. Si ya personalizaste el orden, podés mover el provider en **Re-order**.
4. Tocá la isla para ver las sesiones. La mano indica decisiones pendientes. Podés permitir una vez o rechazar un comando `bash` corto de una sola línea, o elegir una opción de una pregunta simple. Si la pregunta admite texto libre, **Otra respuesta en OpenChamber** abre la sesión sin enviar nada. Para eso y para otras solicitudes, instalá la app oficial de OpenChamber y conectala al mismo hub.

La línea muestra el proyecto. Al expandir, vas a ver el nombre de la máquina si el hub lo informa y la descripción de cada opción cuando esté disponible. Si el contenido no cabe, usá **Subir** y **Bajar**. En Essentials 23.1, deslizar hacia la cámara cierra la isla.

En **Brief**, tocá la tarjeta de OpenChamber para ver las sesiones y responder. Tocá la chincheta de una sesión activa o reciente para fijarla. Seguirá arriba aunque termine, incluso después de bloquear el teléfono. Tocá la misma chincheta para soltarla o elegí otra sesión. Deslizá hacia la derecha para volver a Brief.

Al final de la lista en Brief están las **Cuotas restantes** de los proveedores configurados en el hub. Cada límite muestra el porcentaje disponible o el saldo informado y, si existe, el próximo reinicio en la hora del teléfono. Usá **Actualizar** para volver a consultarlas.

<img src="docs/images/brief.png" width="350" alt="Tarjeta de OpenChamber en Brief con la sesión «Revisar el login» fijada">
<img src="docs/images/quotas.png" width="350" alt="Porcentajes restantes de OpenAI y Anthropic y fechas de reinicio de los límites de cinco horas y siete días">

**Desconectar** borra el acceso guardado en Android. Para invalidar el token también en el servidor, revocá el cliente en OpenChamber. Si el token vence, desconectá y volvé a conectar.

## Sesiones y resultados

En **Ver sesiones** podés seguir el comando o archivo en uso y el tiempo transcurrido del turno. Debajo del proyecto y la máquina aparece el modelo. El porcentaje de contexto usa los tokens del último paso medido y la capacidad del modelo en ese proyecto. Si falta alguno de esos datos, se omite el porcentaje.

El triángulo amarillo indica cinco minutos sin actividad observada o un comando `bash` o `shell` que lleva diez minutos en ejecución. El aviso es orientativo. Tocá el título para abrir el chat. Para interrumpir el turno, tocá el cuadrado rojo, revisá la sesión, el proyecto y la máquina, y confirmá con **Detener**. Los cambios hechos hasta ese momento se conservan. El contador, los avisos y el cuadrado requieren que el hub informe el inicio del turno. Las decisiones pendientes tienen prioridad.

Al desbloquear, una sola tarjeta agrupa las sesiones que terminaron y las solicitudes que siguen pendientes. El aviso de sesiones finalizadas dura 20 segundos en la isla compacta. Después podés consultar el resumen en Brief. Tocá una fila para revisar el resultado en OpenChamber o responder desde la isla. **Cerrar resumen** descarta la tarjeta.

**Recientes** guarda en memoria el último aviso de éxito o error de hasta diez sesiones. Tocá uno para leer la vista previa. Si aparece el total de archivos y líneas, tocalo para ver las rutas y el detalle por archivo.

<img src="docs/images/sessions.png" width="350" alt="Dos sesiones con modelo, contexto y avisos amarillos por un comando largo y por inactividad">
<img src="docs/images/recap.png" width="350" alt="Resumen al desbloquear con un permiso pendiente, una sesión completada y otra con error">
<img src="docs/images/changes.png" width="350" alt="Resultado con líneas agregadas y eliminadas por archivo">

## HTTP en red local

Desde la 0.1.1, **Conectar por HTTP** acepta IP privadas, loopback, IPv6 local y direcciones `100.64.0.0/10` como las de Tailscale. También admite nombres cortos y los sufijos `.local`, `.lan`, `.home.arpa` y `.ts.net` cuando resuelven a una IP permitida. El cliente comprueba las IP al abrir cada conexión HTTP y omite los proxies del sistema para ese tráfico.

**HTTP transmite las credenciales y el contenido sin cifrar y no verifica la identidad del hub.** Al desbloquear, la app puede reconectarse a la misma IP en otra red. Preferí HTTPS o una VPN de confianza. Si usás una IP de la LAN, desconectá el hub antes de cambiar a una red que no controlás.

## Alcance de la v0

- Un hub incluye sus máquinas. No hay conexión separada por máquina, soporte de relay, headers de proxy ni redirecciones.
- Mientras Essentials mantiene el provider vinculado y el teléfono está desbloqueado, `/api/notifications/stream` avisa de cambios. Al conectar, recibir eventos o abrir la isla, se consulta `/api/sessions/status`. La app de configuración muestra una consulta puntual con **Actualizar**.
- La lista expandida abre un WebSocket global solo mientras muestra sesiones en curso. Al abrirla, consulta el último mensaje de hasta seis sesiones para identificar herramientas que ya estaban en ejecución. El contador se actualiza en el teléfono. Si falta la actividad detallada, podés tocar **Actualizar**.
- Al bloquear, apagar la pantalla o perder el host, se cierran las conexiones y se borra **Recientes**. Para el resumen se guarda la hora de bloqueo y para la sesión fijada, su ID. **Desconectar** borra ambos. No hay polling periódico ni foreground service. Las notificaciones con la pantalla apagada dependen de la app oficial y su configuración de push.
- Al desbloquear, además de recuperar el estado activo, se consultan hasta 200 sesiones recientes. Se incluye el último turno por sesión si el hub informa su resultado y `time.idle` dentro del intervalo. Puede faltar actividad si una máquina no responde o si hubo varios turnos en la misma sesión.
- Al llegar al umbral del aviso amarillo, la isla comprueba las marcas de tiempo del último mensaje y sus herramientas. También usa la actividad en vivo mientras la lista está abierta. Fuera de ella, los avisos dependen de los datos que conserva el hub y se vuelven a comprobar al abrir.
- Un permiso puede cambiar sin que el servidor emita un aviso. Antes de responder se verifican de nuevo la sesión, el directorio y la solicitud completa. Si el estado está incompleto o cambió, no se envía la respuesta.
- **Detener** vuelve a consultar la sesión, el directorio, el estado y el inicio del turno antes de enviar `interrupt`. Si cambiaron o hay una solicitud pendiente, incluso una que la isla no reconoce, cancela el envío. La API interrumpe por sesión: un cambio de turno entre la última consulta y el POST sigue siendo posible. La app no reintenta el envío.
- Los avisos dependen de lo que emita el hub. El último resultado ocupa la celda durante 20 segundos. Al abrirlo, la isla pide el mensaje original si el aviso incluye su ID. Solo recupera saltos de línea si el texto coincide y respeta el recorte del aviso.
- La isla consulta los cambios al abrir el resultado. Busca el mensaje y su prompt en hasta 200 mensajes, sin cruzar el inicio del turno. Si no puede asociarlos, omite el resumen. Por HTTP, los eventos, mensajes y diffs también viajan sin cifrar.
- El catálogo de modelos se consulta al expandir, por directorio. Las cuotas se consultan solo en la lista de Brief, con hasta tres consultas simultáneas. Si un proveedor tarda más de 1,5 segundos o falla, los demás siguen disponibles.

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

Falta probar las novedades con un hub real, medir el consumo en reposo y verificar Doze y la convivencia con Duo y Apple Music en hardware.
