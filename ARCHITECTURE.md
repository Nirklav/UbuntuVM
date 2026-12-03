# Архитектура UbuntuVM и оптимизация вывода

Графический бэкенд откладывает чтение пикселей из GPU, пока к рабочему столу никто не подключён. До трёх отдельных приложений Ubuntu могут одновременно выводиться через `AHardwareBuffer` в дополнение к рабочему столу. По этому пути пиксели остаются на GPU от Xorg до SurfaceFlinger.

## Как запускается Ubuntu

`VmService` запускает нативный supervisor через `UmlEngine`. Supervisor управляет ядром ARM64 User-Mode Linux, сетевым бэкендом на libslirp и графическим бэкендом. ARM64-приложения Ubuntu выполняют инструкции на CPU телефона. Их системные вызовы обрабатывает ядро UML, которое работает в пользовательском пространстве Android. По умолчанию VM получает 4 ГиБ RAM и 4 vCPU с `seccomp=auto`. При переходе на `ptrace` UML работает с одним vCPU. Графический процесс использует код `vhost-user-gpu` из QEMU. Полноценный QEMU используется в тесте гостевого образа на ПК. [Запуск UML](app/src/main/java/dev/ubuntuvm/app/UmlEngine.java#L47) · [Supervisor](build-uml/supervisor.c#L135) · [Тест гостевого образа](README.md#test-the-guest-on-a-pc)

## Как кадр доходит до экрана Android

```mermaid
flowchart TD
    A["Рабочий стол GNOME / Xorg"] --> B["Mesa → virtio-gpu → vhost-user"]
    B --> C["VirGL → Android EGL / GLES"]
    C -->|Аппаратный вывод| D["GPU-копия в AHardwareBuffer"]
    D --> E["SurfaceControl"]
    C -->|Резервный вывод рабочего стола| F["glReadPixels → Pixman → memfd"]
    F --> G["ANativeWindow → TextureView"]
    G --> SF["SurfaceFlinger"]
    H["Отдельное приложение Ubuntu"] -->|Аппаратный вывод| W["XComposite → XRender → DRI3"]
    W --> C
    H -->|Резервный режим| I["Xtigervnc + Openbox"]
    I --> J["RAW RFB → Python relay → libslirp"]
    J --> K["Java: преобразование пикселей → Bitmap → Canvas"]
    K --> SF
    E --> SF
    SF --> Z["Экран"]
```

**Рабочий стол.** VirGL выполняет графические команды через Android EGL и GLES. `glBlitFramebuffer` копирует изменившуюся область из текстуры VirGL в один из трёх аппаратных буферов. Сокет передаёт дескрипторы буферов и acquire fences. Приложение передаёт буфер в `SurfaceControl`, а release fence определяет, когда его можно использовать снова. При переходе VirGL на вывод через общую память `glReadPixels` читает пиксели на CPU, Pixman переносит их в `memfd`, а Android копирует изменившуюся область в `ANativeWindow`. У режима virtio-gpu без 3D-ускорения тот же вывод через общую память без чтения из GPU. RFB-соединение рабочего стола с Xorg обслуживает ввод и буфер обмена. Старые гостевые диски с `Xtigervnc` передают по RFB и кадры рабочего стола. [Вывод VirGL](build-uml/android-services/uml-virgl.inc.c#L129) · [Общая память](build-uml/android-services/uml-framebuffer.inc.c#L115) · [Вывод в Android](build-uml/framebuffer.c#L238) · [RFB-сеанс](app/src/main/java/dev/ubuntuvm/app/RfbSession.java#L108) · [Запуск X-сервера](build-ubuntu/files/usr/local/libexec/ubuntuvm/display.sh)

**Отдельные окна.** Новый гостевой образ выделяет до трёх сеансов вывода Xorg через VirGL и `AHardwareBuffer`. Если все аппаратные слоты заняты, приложение запускается в отдельном X11-сеансе с `Xtigervnc` и Openbox. Этот режим также используется со старыми образами и несовместимыми приложениями. Его RFB-поток проходит через Python-ретранслятор и libslirp к Android. `RfbSession` преобразует сырые пиксели в Java, обновляет `Bitmap` и запрашивает перерисовку. При полном обновлении окна `1600 × 900` на 60 кадрах/с полезная нагрузка RAW составила бы **346 МБ/с**. Фактический объём зависит от размера изменившихся областей. [Брокер окон](build-ubuntu/files/usr/local/libexec/ubuntuvm/app-windows.py) · [Маршрутизация сокетов](build-uml/android-services/uml-network.c#L194) · [RFB-сеанс](app/src/main/java/dev/ubuntuvm/app/RfbSession.java)

## Приоритеты оптимизации

### 1. Убрать чтение из GPU без зрителя

При закрытии framebuffer-соединения бэкенд сбрасывает аппаратный режим. Очередной `RESOURCE_FLUSH` может дойти до синхронного `glReadPixels`, хотя публикация отключена. Это возможно при свёрнутом рабочем столе, в том числе при работе только с отдельным Android-окном. Вместо чтения бэкенду достаточно отметить, что содержимое изменилось, и подготовить полный кадр при следующем подключении. Для активного программного режима можно отдельно проверить объединение нескольких `FLUSH` перед чтением, чтобы обновлять общую память один раз за опубликованный кадр. [Отключение клиента](build-uml/android-services/uml-framebuffer.inc.c#L94) · [Обработка `FLUSH`](build-uml/android-services/uml-virgl.inc.c#L434)

### 2. Переиспользовать вывод через AHardwareBuffer для отдельных окон

На Galaxy SM-F971B с Adreno 840 проверено, что ресурс перекрытого X11-окна размером `320 × 240` можно получить через DRI3 и VirGL, скопировать в `AHardwareBuffer` и проверить на GPU. Проба подтвердила два изображения одного оконного ресурса. Она выполняла разовые копии фиксированного размера. [Проба оконного ресурса](build-ubuntu/window-probe.md)

Оконный поток запрашивает кадр по XDamage. XRender собирает окно и видимые в его границах диалоги и меню в отдельный GPU-пиксмап. Помощник экспортирует его через DRI3, дожидается завершения рисования и отправляет идентификатор ресурса, ширину и высоту. VirGL переносит кадр в один из трёх `AHardwareBuffer` в пуле этого потока. Android показывает буфер через `SurfaceControl`. Гость переиспользует пиксмап после сигнала acquire fence. SurfaceFlinger возвращает release fence для повторного использования аппаратного буфера. При resize новый ресурс получает новое поколение буферов в своём потоке. Пиксели идут через два GPU-переноса, а по libslirp передаются команды управления и метаданные. Приложения используют общий ввод X11. Перед нажатием помощник проверяет, какое окно получит событие, и удерживает блокировку между нажатием и отпусканием. [Помощник X11](build-ubuntu/window-stream.c) · [Протокол вывода](build-uml/android-services/uml-display-protocol.h) · [Обработка кадра в Android](app/src/main/java/dev/ubuntuvm/app/RfbSession.java)

На Galaxy SM-F971B проверены аппаратный вывод Nautilus, resize и ввод в поле пути. На тестовом GTK-окне проверены смена кадров, клавиатура, указатель, всплывающее меню, модальный диалог, возврат фокуса и закрытие из меню Android. Стартовый обзор GNOME удерживает ввод, поэтому при запуске GPU-окна брокер закрывает его через D-Bus. [Интерфейс GNOME Shell 46](https://github.com/GNOME/gnome-shell/blob/46.0/data/dbus-interfaces/org.gnome.Shell.xml)

В прогоне с двумя аппаратными потоками на том же Galaxy одновременно работали Files и Terminal. Оба окна изменили размер, клавиатурный ввод переключался между ними, а указатель открыл папку в Files. После закрытия Terminal его слот заняло Settings. При занятых слотах Terminal показал вывод команды в резервном сеансе TigerVNC.

### 3. Измерять нагрузку гостя отдельно от задержки вывода

В архивном прогоне Firefox с четырьмя vCPU на одном интервале просмотра видео получилось **51,6 CPU-секунды** в потоках ядра UML, **41,3** в гостевом userspace, **10,3** в графическом процессе и **0,25** в сетевом. Суммы характеризуют время на CPU по трассе с потерей части событий. Для сравнения конфигураций стоит повторить одну локальную нагрузку при 2 и 4 vCPU и отдельно сравнить GNOME с лёгкой X11-сессией. Трасса `firefox-perf-smp4.perfetto-trace` и сводка `firefox-perf-cpu-smp4.txt` находятся в локальном каталоге `build/adb-diagnostics`.

MediaCodec аппаратно декодирует подходящие видеопотоки, затем Android копирует плоскости YUV420 и отправляет их обратно в Ubuntu через сокет и драйвер UML. Несжатый поток `1080p60` означает примерно **187 МБ/с** полезных данных до учёта повторных копий. Для видео имеет смысл измерить стоимость распаковки плоскостей, передачи и повторной загрузки кадра в графический конвейер. [MediaCodecBridge](app/src/main/java/dev/ubuntuvm/app/MediaCodecBridge.java#L319) · [Драйвер UML](build-uml/codec-kern.c#L66) · [Приём кадра в FFmpeg](build-ubuntu/mediacodec-ffmpeg.inc.c#L245)

Для обычной установки APK разумно сохранить UML и текущий путь `VirGL → AHardwareBuffer → SurfaceFlinger`. AVF с собственным ядром имеет смысл исследовать на управляемом устройстве с необходимыми разрешениями. Устранение `glBlitFramebuffer` стоит рассматривать, если замеры покажут заметный вклад этой GPU-копии в задержку кадра. [Разрешения AVF в AOSP](https://android.googlesource.com/platform/packages/modules/Virtualization/+/refs/heads/main/android/android.system.virtualmachine.res/AndroidManifest.xml)

## Как проверить выигрыш

| Сценарий | Что измерять |
| --- | --- |
| Свёрнутый рабочий стол с продолжающейся анимацией | Число `glReadPixels` во время сворачивания, CPU графического процесса и корректность первого кадра после возврата |
| Прокрутка и изменение размера отдельного окна | CPU гостя и Android, объём переданных пикселей, пропуски кадров, задержку ввода |
| Активный рабочий стол | p50 и p95 времени от `RESOURCE_FLUSH` до фактического показа, площадь GPU-копии, занятость буферов и переходы на резервный режим |

Для аппаратного вывода время показа можно привязать к сигналу present fence, который возвращает `ASurfaceTransactionStats_getPresentFenceFd` на поддерживаемых устройствах. Сравнивать варианты стоит на одинаковом разрешении и одной и той же нагрузке. [Android NDK — present fence](https://developer.android.com/ndk/reference/group/native-activity#asurfacetransactionstats_getpresentfencefd)
