import json
import os
import subprocess
import sys
import tempfile
import uuid
from contextlib import contextmanager
from pathlib import Path
from urllib.parse import quote

ROOT = Path(__file__).resolve().parents[1]
JAVA = Path(os.environ['JAVA_HOME']) / 'bin' / 'java' if 'JAVA_HOME' in os.environ else 'java'
JAR = ROOT / 'src/java/target/carsharing.jar'
PSQL = ['psql', '-XqAt', '-v', 'ON_ERROR_STOP=1', '-v', 'VERBOSITY=verbose']
STATE = '''
    SELECT coalesce(r.zone_id::text, '-'), coalesce(r.cost::text, '-'), c.status,
           coalesce((SELECT string_agg(s.surcharge_type_id || '=' || s.amount, ',' ORDER BY s.surcharge_type_id)
                     FROM surcharge s WHERE s.rental_id = r.rental_id), '-')
    FROM rental r JOIN booking b USING (booking_id) JOIN car c USING (car_id)
    WHERE r.rental_id = {id}
'''


class Database:
    def __init__(self, schema):
        host, port, db, user = (os.environ[key] for key in ('PGHOST', 'PGPORT', 'PGDATABASE', 'PGUSER'))
        self.env = os.environ | {
            'PGOPTIONS': f'-c search_path={schema}',
            'PGCLIENTENCODING': 'UTF8',
            'CARSHARING_DB_URL': f'jdbc:postgresql://{host}:{port}/{quote(db, safe="")}?currentSchema={schema}',
            'CARSHARING_DB_USER': user,
            'CARSHARING_DB_PASSWORD': os.environ.get('PGPASSWORD', ''),
        }

    def sql(self, sql):
        return checked(PSQL + ['-c', sql], self.env)

    def rejected_sql(self, sql, state):
        result = execute(PSQL + ['-c', sql], self.env)
        equals(result.returncode, 1)
        return find(result.stderr, f' {state}:')

    def cli(self, command, id, *fragments):
        stdout = checked([JAVA, '-jar', JAR, command, str(id)], self.env)
        lines = [find(stdout, fragment) for fragment in fragments]
        return '; '.join(dict.fromkeys(lines))

    def rejected_finish(self, id, message):
        result = execute([JAVA, '-jar', JAR, 'finish', str(id)], self.env)
        equals((result.returncode, result.stdout.strip(), result.stderr.strip()), (1, '', message))
        return result.stderr.strip()

    def state(self, id, expected):
        actual = self.sql(STATE.format(id=id))
        equals(actual, expected)
        return actual

    def finish(self, id, state, *fragments):
        output = self.cli('finish', id, *fragments)
        return f'{output} | БД {self.state(id, state)}'


def execute(command, env=None):
    return subprocess.run(command, env=env, text=True, encoding='utf-8', capture_output=True, timeout=30)


def checked(command, env=None):
    result = execute(command, env)
    if result.returncode:
        raise AssertionError(f'Код {result.returncode}\n{result.stdout}{result.stderr}'.strip())
    return result.stdout.strip()


def equals(actual, expected):
    if actual != expected:
        raise AssertionError(f'ожидалось {expected!r}, получено {actual!r}')
    return actual


def find(text, fragment):
    for line in text.splitlines():
        if fragment in line:
            return line.strip()
    raise AssertionError(f'ожидалось {fragment!r}, получено {text!r}')


@contextmanager
def seeded():
    schema = f'kt4_test_{uuid.uuid4().hex}'
    checked(PSQL + ['-c', f'CREATE SCHEMA {schema}'])
    try:
        db = Database(schema)
        checked(PSQL + ['-f', ROOT / 'db/schema.sql', '-f', ROOT / 'db/seed.sql'], db.env)
        yield db
    finally:
        checked(PSQL + ['-c', f'DROP SCHEMA {schema} CASCADE'])


def verify_shape(db):
    counts = db.sql('''
        SELECT (SELECT count(*) FROM information_schema.tables WHERE table_schema = current_schema()),
               (SELECT count(*) FROM information_schema.referential_constraints WHERE constraint_schema = current_schema()),
               (SELECT count(*) FROM rental), (SELECT count(*) FROM zone_point),
               (SELECT count(*) FROM rental_segment), (SELECT count(*) FROM photo),
               (SELECT count(*) FROM surcharge), (SELECT count(*) FROM payment), (SELECT count(*) FROM claim)
    ''')
    return equals(counts, '15|14|3|9|6|29|0|0|0')


def verify_restart(db):
    first = db.finish(2, '-|1311.70|на обслуживании|1=300.00,2=500.00', 'Стоимость поездки: 1311.70')
    db.sql('UPDATE surcharge_type SET amount = 999.00; UPDATE tariff SET drive_price = 0 WHERE tariff_id = 1')
    second = db.cli('show', 2, '1311.70 руб., вне зон завершения', '300.00 руб.', '500.00 руб.', 'на обслуживании')
    third = db.rejected_finish(2, 'Аренда 2: стоимость уже рассчитана')
    state = db.state(2, '-|1311.70|на обслуживании|1=300.00,2=500.00')
    return f'{first} | {second} | {third} | БД {state}'


def verify_competition(db):
    command = [JAVA, '-jar', JAR, 'finish', '2']
    with subprocess.Popen(command, env=db.env, text=True, encoding='utf-8', stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE) as first, subprocess.Popen(
        command, env=db.env, text=True, encoding='utf-8', stdout=subprocess.PIPE, stderr=subprocess.PIPE
    ) as second:
        data = [(process, *process.communicate(timeout=30)) for process in (first, second)]
    ordered = sorted((process.returncode, stdout.strip(), stderr.strip()) for process, stdout, stderr in data)
    equals([item[0] for item in ordered], [0, 1])
    line = find(ordered[0][1], 'Стоимость поездки: 1311.70')
    rejection = equals(ordered[1][1:], ('', 'Аренда 2: стоимость уже рассчитана'))[1]
    return f'0/1 | {line} | {rejection} | БД {db.state(2, "-|1311.70|на обслуживании|1=300.00,2=500.00")}'


def verify_sql_rules(db):
    return ' | '.join(db.rejected_sql(sql, state) for sql, state in (
        ("UPDATE rental_segment SET mode = 'парковка' WHERE segment_id = 1", '23514'),
        ('UPDATE rental_segment SET finished_at = started_at - interval \'1 second\' WHERE segment_id = 1', '23514'),
        ('UPDATE rental SET fuel_end = 101 WHERE rental_id = 1', '23514'),
        ("UPDATE tariff SET drive_price = 'NaN' WHERE tariff_id = 1", '23514'),
        ('UPDATE zone_point SET lat = 91 WHERE zone_id = 1 AND seq_no = 1', '23514'),
        ('UPDATE rental SET booking_id = 999 WHERE rental_id = 1', '23503'),
        ('UPDATE rental SET booking_id = 1 WHERE rental_id = 2', '23505'),
        ('INSERT INTO photo SELECT * FROM photo WHERE inspection_id = 2 AND view_id = 1', '23505'),
        ('DELETE FROM booking WHERE booking_id = 1', '23001'),
    ))


def verify_json_guards(db):
    original = json.loads((ROOT / 'src/java/data.json').read_text(encoding='utf-8'))
    results = []
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / 'data.json'
        for value in (1.5, 2147483648):
            original['client'][0]['client_id'] = value
            path.write_text(json.dumps(original, ensure_ascii=False), encoding='utf-8')
            result = execute([JAVA, '-jar', JAR, path], db.env)
            equals(result.returncode, 1)
            results.append(find(result.stderr, f'client_id должно быть целым числом в диапазоне int: {value}'))
    return ' | '.join(results)


def main():
    version = checked(PSQL + ['-c', 'SHOW server_version'])
    if not version.startswith('18.'):
        raise SystemExit(f'Требуется PostgreSQL 18, получен {version}')
    print(f'PostgreSQL {version}')
    pending = '-|-|в аренде|-'
    cases = [
        ('T01', '', verify_shape),
        ('T02', '', lambda d: d.finish(1, '1|500.10|свободен|-', 'зона «Центр»', '39 мин', '8 мин', '500.10', 'полный')),
        ('T03', '', lambda d: d.finish(2, '-|1311.70|на обслуживании|1=300.00,2=500.00',
                                      'вне зон завершения', '43 мин', '0 мин', '300.00', '500.00', '1311.70', 'Сзади, Салон')),
        ('T04', '', lambda d: d.finish(3, '2|710.70|свободен|-', 'зона «Шереметьево»', '39 мин', '18 мин', '710.70')),
        ('T05', 'UPDATE rental SET finish_lat = 55.8 WHERE rental_id = 1',
         lambda d: d.finish(1, '1|500.10|свободен|-', 'зона «Центр»')),
        ('T06', 'UPDATE rental SET finish_lat = 55.7, finish_lon = 37.5 WHERE rental_id = 1',
         lambda d: d.finish(1, '1|500.10|свободен|-', 'зона «Центр»')),
        ('T07', 'UPDATE rental SET finish_lat = 55.976, finish_lon = 37.42 WHERE rental_id = 3',
         lambda d: d.finish(3, '-|1010.70|свободен|1=300.00', 'вне зон завершения', '1010.70')),
        ('T08', 'DELETE FROM zone', lambda d: d.finish(1, '-|800.10|свободен|1=300.00', 'вне зон завершения')),
        ('T09', 'DELETE FROM zone_point WHERE zone_id = 1 AND seq_no > 2',
         lambda d: f'{d.rejected_finish(1, "Зона 1 должна содержать не менее 3 вершин")} | БД {d.state(1, pending)}'),
        ('T10', '''DELETE FROM zone_point WHERE zone_id = 1 AND seq_no = 4;
                   INSERT INTO zone VALUES (10, 'Перекрытие');
                   INSERT INTO zone_point SELECT 10, seq_no, lat, lon FROM zone_point WHERE zone_id = 1;
                   UPDATE rental SET finish_lat = 55.72, finish_lon = 37.65 WHERE rental_id = 1''',
         lambda d: d.finish(1, '1|500.10|свободен|-', 'зона «Центр»')),
        ('T11', '''UPDATE rental SET fuel_end = 10 WHERE rental_id = 1;
                   UPDATE rental_segment SET finished_at = started_at + interval '1 minute' WHERE segment_id = 1;
                   UPDATE rental_segment SET finished_at = started_at WHERE segment_id = 2;
                   UPDATE rental_segment SET finished_at = started_at + interval '60.000001 seconds' WHERE segment_id = 3''',
         lambda d: d.finish(1, '1|35.70|свободен|-', '3 мин', '0 мин', '35.70')),
        ('T12', 'UPDATE rental SET fuel_end = 9.99 WHERE rental_id = 1',
         lambda d: d.finish(1, '1|1000.10|на обслуживании|2=500.00', 'Фотоосмотр при сдаче: полный', 'Пустой бак', '1000.10')),
        ('T13', 'DELETE FROM rental_segment WHERE rental_id = 1',
         lambda d: f'{d.rejected_finish(1, "Аренда 1: отсутствуют сегменты")} | БД {d.state(1, pending)}'),
        ('T14', 'DELETE FROM photo WHERE inspection_id = 2 AND view_id = 6',
         lambda d: d.finish(1, '1|500.10|свободен|-', 'Фотоосмотр при сдаче: полный')),
        ('T15', 'UPDATE photo_view SET required = false; DELETE FROM inspection WHERE inspection_id = 2',
         lambda d: d.finish(1, '1|500.10|на обслуживании|-', 'Фотоосмотр при сдаче: отсутствует')),
        ('T16', 'UPDATE photo_view SET required = false; DELETE FROM photo WHERE inspection_id = 2',
         lambda d: d.finish(1, '1|500.10|свободен|-', 'Фотоосмотр при сдаче: полный')),
        ('T17', "INSERT INTO inspection VALUES (0, 1, 'сдача', '2026-10-20T09:37:00')",
         lambda d: d.finish(1, '1|500.10|на обслуживании|-', 'Спереди, Сзади, Слева, Справа, Салон')),
        ('T18', "UPDATE car SET status = 'забронирован' WHERE car_id = 1",
         lambda d: f'{d.rejected_finish(1, "Автомобиль А123ВС777: завершение аренды из статуса «забронирован» недопустимо")} | '
                   f'БД {d.state(1, "-|-|забронирован|-")}'),
        ('T19', '', verify_restart),
        ('T20', """UPDATE rental SET fuel_end = 6 WHERE rental_id = 1;
                   ALTER TABLE car ADD CONSTRAINT test_reject_service CHECK (status <> 'на обслуживании')""",
         lambda d: f'{d.rejected_finish(1, "Ошибка базы данных (SQLSTATE 23514)")} | БД {d.state(1, pending)}'),
        ('T21', '', verify_competition),
        ('T22', '', verify_sql_rules),
        ('T23', 'UPDATE rental SET finished_at = NULL, finish_lat = NULL, finish_lon = NULL, fuel_end = NULL WHERE rental_id = 1',
         lambda d: f'{d.rejected_finish(1, "Аренда 1: не зафиксировано окончание поездки")} | БД {d.state(1, pending)}'),
        ('T24', '', lambda d: f'{d.rejected_finish(999, "Аренда 999 не найдена")} | БД {d.state(1, pending)}'),
        ('T25', '', verify_json_guards),
        ('T26', 'DELETE FROM surcharge_type WHERE surcharge_type_id = 1',
         lambda d: f'{d.rejected_finish(2, "Аренда 2: не задана доплата «Завершение вне зоны»")} | БД {d.state(2, pending)}'),
        ('T27', "UPDATE booking SET status = 'отменено' WHERE booking_id = 1",
         lambda d: f'{d.rejected_finish(1, "Аренда 1: бронирование 1 не исполнено")} | БД {d.state(1, pending)}'),
    ]
    failures = 0
    for id, setup, verify in cases:
        try:
            with seeded() as db:
                if setup:
                    db.sql(setup)
                evidence = verify(db)
        except (AssertionError, subprocess.TimeoutExpired) as error:
            failures += 1
            print(f'{id} НЕ ПРОЙДЕН: {error}', flush=True)
        else:
            print(f'{id} ПРОЙДЕН: {evidence}', flush=True)
    print(f'Пройдено {len(cases) - failures}/{len(cases)}')
    sys.exit(bool(failures))


if __name__ == '__main__':
    main()
