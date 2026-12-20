# OpenChamber Island

Provider de [Essentials](https://github.com/sameerasw/essentials) para ver y responder sesiones de OpenChamber en Android 11 o posterior. Usa una celda compacta y deja que Essentials distribuya el espacio entre la cámara, la música y los demás indicadores.

<img src="docs/images/compact.png" width="350" alt="Sesiones activas, solicitud pendiente y resultado en la isla compacta">
<img src="docs/images/permission.png" width="350" alt="Permiso en la isla expandida, con máquina, proyecto, comando y acciones">

## Conectar

1. Instalá Essentials y el APK de OpenChamber Island. La vista previa funciona sin conexión y sus botones son simulados.
2. Ingresá la dirección del hub con el protocolo y el puerto, por ejemplo `http://192.168.1.20:4097` en casa o `https://hub.example.com` en Internet. Usá la IP de la máquina que corre OpenChamber: `localhost` apunta al teléfono. Ingresá la contraseña de OpenChamber o un client token `oc_client_…`. La app intercambia la contraseña por un token en `/auth/session` y guarda la URL y el token cifrados con Android Keystore.
3. Tocá **Abrir Essentials**. Activá **Island** y, en **Island apps**, autorizá **OpenChamber Island**. Essentials comprueba la firma en cada conexión. Si ya personalizaste el orden, podés mover el provider en **Re-order**.
4. Tocá la isla para ver las sesiones. La mano indica decisiones pendientes. Podés permitir una vez o rechazar un comando `bash` corto de una sola línea, o elegir una opción de una pregunta simple. Si la pregunta admite texto libre, **Otra respuesta en OpenChamber** abre la sesión sin enviar nada. Para eso y para otras solicitudes, instalá la app oficial de OpenChamber y conectala al mismo hub.

La línea muestra el proyecto. Al expandir, vas a ver el nombre de la máquina si el hub lo informa y la descripción de cada opción cuando esté disponible. Si el contenido no cabe, usá **Subir** y **Bajar**. En Essentials 23.1, deslizar hacia la cámara cierra la isla.

En **Brief**, tocá la tarjeta de OpenChamber para ver las sesiones y responder. Deslizá hacia la derecha para volver a Brief.

<img src="docs/images/brief.png" width="350" alt="Tarjeta de Brief con el estado «1 sesión activa» debajo de OpenChamber">

**Desconectar** borra el acceso guardado en Android. Para invalidar el token también en el servidor, revocá el cliente en OpenChamber. Si el token vence, desconectá y volvé a conectar.

### HTTP en red local

Desde la 0.1.1, **Conectar por HTTP** acepta IP privadas, loopback, IPv6 local y direcciones `100.64.0.0/10` como las de Tailscale. También admite nombres cortos y los sufijos `.local`, `.lan`, `.home.arpa` y `.ts.net` cuando resuelven a una IP permitida. El cliente comprueba las IP al abrir cada conexión HTTP y omite los proxies del sistema para ese tráfico.

**HTTP transmite las credenciales y el contenido sin cifrar y no verifica la identidad del hub.** Al desbloquear, la app puede reconectarse a la misma IP en otra red. Preferí HTTPS o una VPN de confianza. Si usás una IP de la LAN, desconectá el hub antes de cambiar a una red que no controlás.

## Alcance de la v0

- Un hub incluye sus máquinas. No hay conexión separada por máquina, soporte de relay, headers de proxy ni redirecciones.
- Mientras Essentials mantiene el provider vinculado y el teléfono está desbloqueado, `/api/notifications/stream` avisa de cambios. Al conectar, recibir eventos o abrir la isla, se consulta `/api/sessions/status`. La app de configuración muestra una consulta puntual con **Actualizar**.
- Al apagar la pantalla o perder el host, se cierra el stream. Al desbloquear, se recupera el estado. No hay polling periódico ni foreground service. Las notificaciones con la pantalla apagada dependen de la app oficial y su configuración de push.
- Un permiso puede cambiar sin que el servidor emita un aviso. Antes de responder se verifican de nuevo la sesión, el directorio y la solicitud completa. Si el estado está incompleto o cambió, no se envía la respuesta.
- Los avisos de éxito y error dependen de lo que emita el hub. El último resultado dura 20 segundos. Al expandir una vista previa sin saltos de línea, la isla pide el mensaje original si el aviso incluye su ID. Solo recupera los saltos si el texto coincide y respeta el recorte del aviso. Por HTTP, el mensaje original también viaja sin cifrar.
- Brief muestra un resumen en la tarjeta ancha y en la cuadrada. Las cuotas y el consumo de tokens quedan fuera de esta versión.

## Compilar

Con Android SDK 37, `ANDROID_HOME` y JDK 25:

```sh
./gradlew :app:test :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleRelease
```

Los APK quedan en `app/build/outputs/apk/`. Debug y release aplican las mismas reglas de red. Release se firma si existen `~/.android/openchamber-island/release.p12` (alias `island`) y `storepass` en esa carpeta. Conservá ambos archivos privados y respaldados para actualizar sin cambiar la firma. Sin ellos se genera un APK release sin firmar.

`vendor/essentials` contiene las fuentes de `island-sdk` e `island-sdk-compose` y las reglas de R8 de [Essentials 9917a4e](https://github.com/sameerasw/essentials/tree/9917a4e07d99f36959a194caee38ca9053889ab1). La [licencia MIT](app/src/main/assets/essentials-LICENSE.txt) también se incluye en el APK.

## Verificación

Capturas de Android 17 arm64 con Essentials 23.1 y datos sintéticos. En el emulador se probó la vinculación, la actualización por SSE, las dos acciones de permiso, una pregunta, una solicitud ya resuelta desde otro cliente y la suspensión al apagar la pantalla. Falta medir consumo y verificar la distribución con Duo y Apple Music en hardware.
