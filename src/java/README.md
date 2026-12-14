# Завершение аренды на Java

Команда `finish` читает данные выбранной аренды из PostgreSQL. Программа определяет зону завершения, рассчитывает стоимость поездки, проверяет обязательные ракурсы фотоосмотра и меняет статус автомобиля. Зона, стоимость, доплаты и статус записываются одной транзакцией. Команда `show` читает сохранённые результаты

## Среда

Проверено на JDK 25.0.1, Maven 3.9.9, сервере PostgreSQL 18.7 и клиенте `psql` 18.6. Maven загружает драйвер pgJDBC 42.7.15 и Jackson 2.23.0 и включает их в `carsharing.jar`. Jackson нужен для запуска примера КТ3 из JSON. Для автоматической проверки нужен Python 3.11 или новее без сторонних пакетов

Команды ниже выполняются из корня репозитория или распакованного архива КТ4. Для запуска сервера в примере нужен Docker с образом PostgreSQL 18.7. Можно использовать доступный сервер PostgreSQL 18 и пустую базу. Для проверки приложением владельцу базы нужны права на чтение и запись, для тестов - ещё и право создания схем

## Подготовка данных и сборка

В отдельном терминале выберите локальный порт, если 55432 занят. Пароль для одноразового сервера создаётся локально и передаётся через окружение

```sh
export PGHOST=127.0.0.1 PGPORT=55432 PGDATABASE=carsharing PGUSER=postgres
export POSTGRES_PASSWORD="$(openssl rand -hex 18)"
export PGPASSWORD="$POSTGRES_PASSWORD"
docker run --rm -d --name kt4-carsharing -p "127.0.0.1:$PGPORT:5432" \
  -e POSTGRES_DB="$PGDATABASE" -e POSTGRES_PASSWORD postgres:18
```

После сообщения `accepting connections` от `pg_isready` создайте таблицы и загрузите демонстрационные данные

```sh
pg_isready
psql -X -v ON_ERROR_STOP=1 -f db/schema.sql -f db/seed.sql
export CARSHARING_DB_URL="jdbc:postgresql://$PGHOST:$PGPORT/$PGDATABASE"
export CARSHARING_DB_USER="$PGUSER" CARSHARING_DB_PASSWORD="$PGPASSWORD"
java -version
mvn -version
mvn -B -f src/java/pom.xml clean package
```

`mvn -version` должен показывать JDK 25. В macOS его можно выбрать командой `export JAVA_HOME="$(/usr/libexec/java_home -v 25)"`, затем добавить `"$JAVA_HOME/bin"` в `PATH`. Если `mvn` доступен только в IntelliJ IDEA, добавьте его каталог `plugins/maven/lib/maven3/bin` в `PATH`

## Запуск

```sh
java -jar src/java/target/carsharing.jar finish 1
java -jar src/java/target/carsharing.jar finish 2
java -jar src/java/target/carsharing.jar finish 3
java -jar src/java/target/carsharing.jar show 2
psql -X -v ON_ERROR_STOP=1 -f db/queries.sql
```

| Аренда | Зона | Стоимость, руб. | Фотоосмотр при сдаче | Статус автомобиля |
| --- | --- | --- | --- | --- |
| 1 | Центр | 500,10 | полный | свободен |
| 2 | вне зон | 1311,70 | отсутствуют снимки «Сзади» и «Салон» | на обслуживании |
| 3 | Шереметьево | 710,70 | полный | свободен |

Отдельный процесс `show 2` выведет стоимость `1311.70`, две сохранённые доплаты `300.00` и `500.00` и текущий статус автомобиля. В запросах `db/queries.sql` для аренды 2 значение `zone_id` равно `NULL`, а в `surcharge` есть только две строки этой аренды. Запрос комплектности возвращает `{Сзади,Салон}`. При повторном `finish 2` команда вернёт код 1 с сообщением «Аренда 2: стоимость уже рассчитана»

Порядок выбора при пересечении зон задан `zone_id` по возрастанию. Для сдачи берётся первый фотоосмотр в порядке `inspection_id`. Зоны требуют минимум три вершины, аренда для расчёта требует хотя бы один сегмент и зафиксированный конец поездки. Завершение аренды меняет только статус автомобиля: координаты и топливо в `car` остаются текущими показаниями автопарка. Результат проверки фотоосмотра выводится при расчёте и влияет на статус. Оплата и претензии представлены таблицами модели

## Повторение проверок

Протокол, исходные условия и ожидаемые результаты приведены в [`tests/test_cases.md`](../../tests/test_cases.md). Запуск автоматической проверки на PostgreSQL 18 через тот же `psql`

```sh
python3 tests/verify.py
```

Проверка создаёт отдельную схему для каждого сценария и удаляет её по завершении. Таблицы `public` и результаты демонстрационного запуска сохраняются. Установите `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER` и `PGPASSWORD` как в примере; программа проверки собирает из них отдельный адрес JDBC. При ручном повторе всех `finish` начните с пустой демонстрационной базы и снова загрузите `schema.sql` и `seed.sql`. Для одноразового контейнера достаточно остановить его и заново выполнить шаги подготовки

```sh
docker stop kt4-carsharing
```

В полном репозитории и архиве КТ4 остаётся режим КТ3 для чтения `data.json`. Он работает без PostgreSQL. Проверка эквивалентности из полного репозитория

```sh
python3 src/main.py src/java/data.json > src/java/target/python.txt
java -jar src/java/target/carsharing.jar src/java/data.json > src/java/target/java.txt
diff -u src/java/target/python.txt src/java/target/java.txt
```

## Экспорт физической модели в PNG

Редактируемая схема [er_physical.drawio](../../models/er_physical.drawio) и [готовое изображение](../../models/er_physical.png) лежат в `models/`. Чтобы заново получить PNG на macOS, выполните из корня распакованного архива команду для настольной версии draw.io

```sh
/Applications/draw.io.app/Contents/MacOS/draw.io -x -f png -s 3 -b 10 -o models/er_physical.png models/er_physical.drawio
```

Команда перезапишет PNG в тройном масштабе с полем 10 пикселей. Подключение к PostgreSQL для экспорта не требуется
