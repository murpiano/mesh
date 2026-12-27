<h1><img src="docs/logo.png" width="48" valign="middle" alt=""> Mesh</h1>

Русский&emsp;[English](README.en.md)

<p><img src="resources/screenshots/1-ru.png" width="24.5%" alt="Список устройств Android"><img src="docs/screenshot-gap.png" width="4" height="1" alt=""><img src="resources/screenshots/2-ru.png" width="24.5%" alt="Чат с сопряжённым ПК"><img src="docs/screenshot-gap.png" width="4" height="1" alt=""><img src="resources/screenshots/3-ru.png" width="24.5%" alt="Общие папки Android"><img src="docs/screenshot-gap.png" width="4" height="1" alt=""><img src="resources/screenshots/4-ru.png" width="24.5%" alt="Трансляция экрана Android"></p>

---

Mesh объединяет ПК с Windows, смартфоны Android и совместимые Android TV в одной локальной сети. Подключайте устройства для переписки, обмена папками и трансляции экрана; поддержка телевизоров экспериментальная.

[![CI](https://github.com/murpiano/mesh/actions/workflows/ci.yml/badge.svg)](https://github.com/murpiano/mesh/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/murpiano/mesh?color=informational)](https://github.com/murpiano/mesh/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-informational)](LICENSE)

[Скачать](https://github.com/murpiano/mesh/releases/latest)&emsp;[Демонстрация](https://murpiano.github.io/mesh/)

[Возможности](#возможности)&emsp;[Установка](#установка)&emsp;[Ограничения](#ограничения)

## Возможности

Откройте Mesh на обоих устройствах, выберите второе устройство и введите шестизначный код сопряжения. В чате можно отправлять текст и запрашивать текстовый буфер обмена другого устройства. У каждого устройства есть папка `mesh-[device name]`. Папку телефона можно закрепить как сетевой диск Windows; папка ПК появляется в хранилище Android при активном подключении. Устройства могут транслировать экран друг другу, а совместимые телевизоры могут быть доступны для трансляции даже без установленного Mesh.

## Скриншоты

Приём экрана ПК и телевизора на телефоне, общие папки в Проводнике Windows.

<p><img src="resources/screenshots/pc-ru.png" width="32%" alt="Приём экрана ПК на Android"><img src="docs/screenshot-gap.png" width="4" height="1" alt=""><img src="resources/screenshots/tv-ru.png" width="32%" alt="Приём экрана ТВ на Android"><img src="docs/screenshot-gap.png" width="4" height="1" alt=""><img src="resources/screenshots/share.png" width="32%" alt="Папки ТВ и телефона в Проводнике Windows"></p>

## Как это работает

### Обнаружение и сопряжение

Приложения находят друг друга через mDNS в локальной сети. При сопряжении сравнивается шестизначный код, сформированный из сертификатов обоих устройств и новых случайных значений, после чего сертификат другого устройства сохраняется. Последующие подключения используют эту запись доверия.

### Общая папка

Папка Android находится в общем хранилище, папка Windows – в документах. Пока приложения подключены и обмен включён, Windows подключает папку телефона через локальный мост WebDAV, а Android копирует папку ПК в общее хранилище.

На телевизорах с Android 10 и новее Mesh использует `Download/Mesh/mesh-[device name]` для своей и полученных папок. Запросите доступ в разделе общих папок и подтвердите его на другом устройстве. Изменения синхронизируются при активных обмене и подключении; полученные копии Android остаются доступны локально после отключения. Если совместимый файловый менеджер не установлен, Mesh предлагает собственный браузер папок для ТВ.

### Трансляция экрана

После системного подтверждения приложения могут передавать экран между сопряжёнными устройствами. Варианты подключения к ТВ зависят от отправителя, телевизора и сети. На Android режим Screen (Google Cast) передаёт экран из Mesh и предлагает настройки качества, поворота и звука. Захват звука зависит от версии Android, приложения-источника и приёмника. Для трансляции экрана Windows на Google Cast TV также нужен FFmpeg на ПК или `ffmpeg.exe` рядом с Mesh; в комплект загрузки он не входит.

## Установка

[Скачать](https://github.com/murpiano/mesh/releases/latest)

### Для пользователей

Выберите файл для своего устройства. Любой вариант устанавливается или запускается без интернета; для подключения устройства должны находиться в одной локальной сети.

| Устройство | Файл |
|---|---|
| Windows 10/11, x64 – установщик | [Mesh-windows-x64-setup.exe](https://github.com/murpiano/mesh/releases/latest/download/Mesh-windows-x64-setup.exe) |
| Windows 10/11, x64 – переносимый ZIP | [Mesh-windows-x64.zip](https://github.com/murpiano/mesh/releases/latest/download/Mesh-windows-x64.zip) |
| Android 8.0 или новее | [Mesh-android.apk](https://github.com/murpiano/mesh/releases/latest/download/Mesh-android.apk) |

На совместимых Android TV используется тот же APK. Режим ТВ проверялся на телевизоре с Android 11; другие прошивки не проверены. Установите APK и откройте Mesh перед сопряжением. Для приёма экрана на ТВ откройте вкладку трансляции сопряжённого устройства и выберите приём.

Установщик Windows добавляет Mesh в меню «Пуск» и список приложений. Переносимый ZIP можно распаковать и запустить без установки. APK установите на телефон. Windows может показать предупреждение SmartScreen: исполняемый файл не подписан. Автозапуск Windows включается в настройках. Новую версию устанавливайте поверх текущей. Отладочная сборка – отдельное приложение Mesh Dev со своими сопряжениями.

Для удаления используйте список установленных приложений Windows либо удалите переносимый файл, затем удалите приложение Android. Настройки и сопряжения Windows останутся в `%AppData%\Mesh`, папка телефона `mesh-[device name]` – в общем хранилище. Ненужный закреплённый сетевой диск отключите через Mesh или Проводник.

### Для разработчиков

Для настольного приложения нужен .NET 8 SDK в Windows; для Android – JDK 17 и Android SDK. Процесс выпуска создаёт установщик Windows, переносимый исполняемый файл и подписанный APK.

```bash
git clone https://github.com/murpiano/mesh.git
cd mesh

dotnet test src/windows/Mesh.sln
dotnet publish src/windows/Mesh.App/Mesh.App.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -o publish

cd android
./gradlew testDebugUnitTest assembleDebug
```

Исполняемый файл ПК находится в `publish/`, отладочный APK – в `android/app/build/outputs/apk/debug/`. Сборка подписанных выпусков описана в [Release assets](.github/workflows/assets.yml).

## Доступ к системе

| Доступ | Назначение |
|---|---|
| Локальная сеть | Обнаружение, сопряжение, чат, передача файлов и экрана. |
| Буфер обмена | Чтение текста только по нажатию кнопки получения буфера в чате. |
| `%AppData%\Mesh` | Идентификатор Windows, сопряжения, чат и настройки сетевых дисков. |
| Сетевые диски Windows и `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` | Закрепление папки телефона в Проводнике и запуск Mesh при входе, пока диск закреплён. |
| Служба Windows WebClient | Подключение папки телефона как диска; при первом закреплении может потребоваться разрешение администратора на запуск и настройку службы. |
| Папка телефона `mesh-[device name]` | Обмен размещёнными в ней файлами с сопряжёнными устройствами. |

## Требования

Windows 10/11 x64 и Android 8.0 или новее. Оба устройства должны быть доступны в одной локальной сети; обнаружение требует многоадресной передачи. Для закрепления сетевого диска нужна служба Windows WebClient.

## Настройки

| Данные | Расположение |
|---|---|
| Идентификатор Windows, сопряжения, чат и сетевые диски | `%AppData%\Mesh` |
| Общие файлы телефона | `mesh-[device name]` в общем хранилище Android |
| Общие файлы Android TV | `Download/Mesh/mesh-[device name]` на Android 10 или новее |

## Проверка

```bash
dotnet test src/windows/Mesh.sln
cd android && ./gradlew testDebugUnitTest assembleDebug lintDebug
```

CI выполняет тесты и сборку Windows в Windows, тесты и сборку Android – в Linux.

## Структура проекта

```text
android/               приложение Android и тесты
src/windows/Mesh.Core/ протокол и хранилище Windows
src/windows/Mesh.App/  интерфейс Windows и мост сетевого диска
src/windows/Mesh.Tests/ тесты Windows
docs/                  изображения README
resources/logo/        исходные изображения значка
```

Протокол имеет совместимые реализации для Android и Windows.

## Ограничения

- Одновременно можно подключиться к одному сопряжённому устройству.
- Поддержка ТВ экспериментальная. Доступ к файлам, файловые менеджеры и захват экрана зависят от прошивки телевизора. Старые непустые файлы из прежних каталогов ТВ автоматически не удаляются.
- Сетевой диск доступен при подключении телефона и ПК; за пределами доступной сети Проводник сообщает об ошибке соединения.
- Трансляция на ТВ зависит от отправителя, телевизора и сети. Передача экрана Android и Windows через Google Cast экспериментальная: плавность и звук зависят от приёмника. На некоторых ТВ запуск видеоприложения прерывает трансляцию; в таком случае запустите её заново. Для Windows нужен внешний FFmpeg; другие способы подключения к ТВ могут не поддерживать зеркалирование.
- Приложений для iOS и macOS нет.

---

<a href="https://github.com/murpiano"><img src="resources/murpiano-signature.gif" alt="Authored by murpiano" height="95"></a>
