# MySchedule J5: короткая установка

Пакет переводит веб-приложение на HTTPS-сервер J5 и устанавливает Android launcher APK. APK открывает сайт в системной вкладке браузера (не во встроенном WebView), чтобы Google Sign-In работал в поддерживаемом браузерном контексте.

## Что должно быть готово заранее

- На J5 уже работает старый MySchedule API на `127.0.0.1:8766`.
- Установлены Termux, Python, curl, Nginx и Termux:Boot.
- Домен `https://myschedule-j5.duckdns.org` уже открывается извне.
- В Google Cloud OAuth Web Client в Authorized JavaScript origins добавлен ровно этот origin: `https://myschedule-j5.duckdns.org`.
- Нужен только публичный Google Web Client ID с окончанием `.apps.googleusercontent.com`. Не вводить Google Client Secret, admin token или client API key.

## Установка на J5

1. Распаковать `MySchedule-J5-Setup.zip` в папку Downloads.
2. Открыть Termux.
3. Выполнить `termux-setup-storage`, если доступ к Downloads ещё не выдавался.
4. Перейти в Downloads: `cd ~/storage/downloads`.
5. Перейти в распакованную папку, где лежит каталог `j5-native`.
6. Запустить: `bash j5-native/install.sh`.
7. Если установщик попросит Google Web Client ID, ввести только публичный Client ID. Если он уже записан в конфиге, повторно вводить ничего не нужно.
8. Дождаться двух ответов health с `"ok":true`. Если проверка не пройдёт, установщик автоматически попробует вернуть прежние Nginx, boot и config файлы.

## Установка APK

Установить `MySchedule-J5.apk` на Android. При первом запуске откроется MySchedule в системной вкладке браузера. Это тонкая Android-оболочка: сама авторизация и интерфейс работают на J5 через HTTPS.

## После установки

- Основной адрес: https://myschedule-j5.duckdns.org/
- Проверка сервера: https://myschedule-j5.duckdns.org/health
- База локальных профилей/сессий: `~/myschedule_https/native/data/myschedule.sqlite3`.
- Лог gateway: `~/myschedule_https/native/logs/server.log`.
- Старый schedule API на :8766 остаётся локальным источником расписания и не публикуется напрямую.
- Supabase не удаляется и не выключается этим установщиком. Сначала нужно проверить вход, расписание, архив и реальные сценарии на телефоне.

## Важно

Успешная установка gateway и HTTPS ещё не означает, что вход Google и все функции уже проверены. Для первого входа Google должен разрешать JavaScript origin домена. Роль нового профиля по умолчанию — ученик, класс 6-3; права учителя нельзя назначать через публичный экран приложения.
