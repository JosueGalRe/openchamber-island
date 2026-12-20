# OpenChamber Island

Este APK es un provider externo de Essentials. Mantené los cambios en este repo. Tratá `vendor/essentials` como una copia del SDK oficial. Al actualizarlo, sincronizá ambos módulos, AIDL, reglas de R8 y licencia, y actualizá la revisión en [README.md](README.md#compilar) y los enlaces de esta guía.

## Interfaz e integración

- **Compacto, línea y Brief:** consultá [Island providers](https://github.com/sameerasw/essentials/blob/9917a4e07d99f36959a194caee38ca9053889ab1/docs/ISLAND_PROVIDERS.md) antes de cambiar el payload o el ciclo de vida. Essentials dibuja el compacto y la línea. Usá una celda para dejar espacio a la música, claves estables y únicas, y `priorityOverride` solo mientras haya decisiones pendientes. Usá `peek` para avisar y dejá la expansión al usuario.
- **Vista expandida:** leé [DESIGN.md](DESIGN.md) y [Expanded view](https://github.com/sameerasw/essentials/blob/9917a4e07d99f36959a194caee38ca9053889ab1/docs/ISLAND_PROVIDERS.md#expanded-view). Compartí `IslandPanel` entre la isla, la configuración y la demo. Tomá la geometría de `HostInfo`, informá la altura real y mantené `islandSnapshot` antes del recorte y el fondo. Mostrá el comando completo y mantené fija la decisión seleccionada aunque lleguen eventos.
- **Gestos, animación y vibración:** revisá [Island](https://github.com/sameerasw/essentials/blob/9917a4e07d99f36959a194caee38ca9053889ab1/docs/ISLAND.md#gestures). Essentials controla la transición de la isla y la respuesta háptica de sus gestos. Limitá el feedback propio a acciones internas y comprobalo en la superficie remota.
- **Configuración y controles nuevos:** adaptá la [guía de desarrollo](https://github.com/sameerasw/essentials/blob/9917a4e07d99f36959a194caee38ca9053889ab1/docs/DEVELOPMENT_GUIDE.md) con Compose y Material 3. Usá el tema para la configuración y la paleta semántica de `DESIGN.md` para la isla. Llevá los textos nuevos a `res/values/strings.xml`, con el voseo de la app. Los componentes internos de Essentials quedan fuera del SDK.

## Conexión y decisiones

- Mantené un único SSE por hub, incluidas sus máquinas, mientras el host esté vinculado y la pantalla encendida y desbloqueada. Al bloquear, apagar o perder el host, cancelá la conexión y limpiá el contenido. Al reconectar, recuperá el estado sin polling periódico.
- Una solicitud puede resolverse en otro cliente sin evento SSE. Conservá los pendientes ante `complete: false`. Antes de responder, revalidá sesión, directorio, solicitud completa y vigencia de la conexión en `Hub.reply`. Bloqueá respuestas duplicadas y reintentos automáticos de envío. Derivá solicitudes ambiguas a OpenChamber. La demo nunca envía respuestas.
- Exigí HTTPS para destinos públicos. Para [HTTP local](README.md#http-en-red-local), conservá el aviso previo y usá el cliente de `Hub` sin proxy ni redirecciones. Android habilita HTTP a nivel de app; `LocalDns` limita las IP en cada conexión, incluido SSE. Guardá las credenciales con Android Keystore y mantené la firma estable para conservar la autorización de Essentials.

## Verificación

- Para cambios de código, ejecutá `./gradlew :app:test :app:lintDebug :app:assembleDebug`. Para cambios de firma, SDK o R8, incluí los checks de release del [README](README.md#compilar).
- Si cambia el protocolo, cubrí el caso en `HubTest` con datos sintéticos. Para decisiones obsoletas, verificá que haya cero POST.
- Para cambios visuales o del servicio, probá con Essentials en `android-qa` mediante VMPal. Verificá el estado afectado en la isla real del emulador. Para cambios de conexión, comprobá que el stream pase de uno a cero al apagar y vuelva a uno al desbloquear. Usá el Pixel físico solo por pedido explícito.
