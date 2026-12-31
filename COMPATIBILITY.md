# Сумісні автомобілі

**Українською** · [English](#compatible-cars)

Станом на 31 грудня 2026 року апку перевірено лише на одній машині: **Honda Accord 2011, 2.4**. Решта списку складена за відкритими базами CAN, тому це припущення, а не обіцянка.

## Без CAN-шини

Апка працює в будь-якій машині, але приблизно:

| | З CAN | Без CAN |
|---|---|---|
| Перевірка, чи можна довіряти GPS | так | так |
| Передача місця в Google Maps | так | так |
| Швидкість | з машини | вибираєш вручну |
| Напрямок | машина і телефон | лише телефон, його треба міцно закріпити |
| Прив'язка до доріг | так, уся Україна | ні |

Без CAN місце доводиться часто виправляти кнопкою **I'm here**.

## З CAN-шиною

Профіль для Honda Accord 2011 вбудовано в апку. Для іншої машини потрібен [власний профіль](AI_CAR_SETUP.md): у ньому записано ID і формат її сигналів. «З доробкою» означає, що частину сигналів доведеться шукати заново.

| Автомобіль | Оцінка | Що відомо |
|---|---|---|
| Honda Accord 2011, 2.4 | ✅ Перевірено | Усі чотири сигнали працюють |
| Інші Honda Accord 2008–2012, Acura TSX 2009–2014 | 🟢 Імовірно | Те саме покоління; CAN доступний на OBD-II, 500 кбіт/с [[1]](#джерела) [[2]](#джерела) |
| Honda Civic 2006–2011 | 🟡 Можливо | CAN на OBD-II [[3]](#джерела); у Civic 2008 знайдено ту саму швидкість `0x158` і ще 8 ID, що є в Accord 2011 [[4]](#джерела) |
| Honda Civic 2011–2015, Accord 2012–2017, CR-V 2012–2016 | 🟡 Можливо, з доробкою | Швидкості коліс доступні на OBD-II [[5]](#джерела) [[6]](#джерела) [[7]](#джерела), ID не звірено |
| Honda Civic 2016–2021, CR-V 2017–2022 | 🟡 Можливо, з доробкою | CAN на OBD-II [[8]](#джерела) [[9]](#джерела); швидкість і колеса у форматі Accord 2011 [[10]](#джерела), передача здебільшого має інший ID |
| Acura RDX 2016–2018 | 🟡 Можливо, з доробкою | Швидкість, колеса й передача у тому ж форматі [[10]](#джерела); чи є вони на OBD-II, не перевірено |
| Honda CR-V 2015–2016, Fit/Jazz 2018–2020, HR-V 2019–2022, Pilot 2016–2022, Odyssey 2018–2020, Ridgeline від 2017, Acura ILX 2016–2019 | 🟡 Можливо, з доробкою | Швидкість і колеса у тому ж форматі [[10]](#джерела); чи є вони на OBD-II, не перевірено (для CR-V є [[7]](#джерела)) |
| Honda Accord 2018–2022 | 🟠 Малоймовірно через OBD-II | Racelogic підключається в іншому місці, у ногах водія [[11]](#джерела) |
| Honda з CAN FD (наприклад, Accord і CR-V від 2023) | 🔴 Не розраховано | Апка й адаптер працюють лише зі звичайним CAN |
| Honda Civic Type R (FL5) | 🔴 Ні | На перевіреній машині потрібні повідомлення не виходять на OBD-II [[12]](#джерела) |
| Інші марки | ⚪ Невідомо | Жодної не перевірено. Якщо машина сама передає швидкість на OBD-II звичайним CAN, може вистачити власного профілю |

## Які сигнали потрібні

| Сигнал | CAN ID в Accord 2011 | Якщо його немає |
|---|---|---|
| Швидкість | `0x158` | Швидкість треба вибирати вручну, прив'язка до доріг не працює |
| Швидкості коліс | `0x1D0` | Апка гірше розпізнає зупинки |
| Поворот машини | `0x097` | Напрямок дає лише гіроскоп телефона |
| Передача | `0x188` | Рух назад рахується як рух уперед |

`0x097` немає в жодній зі схем Honda в opendbc, тож на інших моделях саме він найменш певний. Сигнал передачі розшифровано на автоматі; на механіці його, мабуть, немає.

**Обережно:** під тим самим ID інша машина може передавати щось інше. Перша поїздка має бути лише перевіркою, а не навігацією.

## Що ще потрібно

- Телефон з Android 10 або новішим і підтримкою USB OTG. Перевірено лише на Samsung Galaxy S24.
- Адаптер CANable Pro з прошивкою candleLight у режимі «лише слухати».
- Контакти OBD-II: 6 (CAN-H), 14 (CAN-L), 4 (маса). Швидкість шини зазвичай 500 кбіт/с; іншу (125, 250 або 1000) можна вказати в профілі. Резистор 120 Ом на адаптері має бути вимкнений.

## Як перевірити свою машину

1. Заведи двигун. **Не роби цього лише з увімкненим запалюванням:** акумулятор може швидко сісти, особливо взимку.
2. Підключи CANable до OBD-II і до телефона та відкрий апку. Зелена смуга **Car data OK** під профілем означає, що машина передає CAN. Чи підходить профіль, вона не показує.
3. Натисни **START MONITORING**, а потім **START RECORDING**.
4. Проїдь кілька хвилин у безпечному місці: повороти в обидва боки, кілька зупинок, трохи заднім ходом. Не торкайся телефона під час руху.
5. Зупини запис. У `Downloads/GNSS Resilience` має з'явитися файл `gnss_can_….log.gz`. Якщо його немає, машина не передає CAN на OBD-II або адаптер під'єднано неправильно.

Далі сигнали може знайти ШІ, який уміє запускати код: дай йому інструкцію [AI_CAR_SETUP.md](AI_CAR_SETUP.md).

Файли запису містять твій маршрут, тому не публікуй їх відкрито. Для перевірки сумісності вистачить моделі, року, типу коробки й файлу `gnss_can`.

## Джерела

1. [Racelogic: Accord 2008–2012](https://www.racelogic.co.uk/_downloads/vbox/Vehicles/Other/Docs/Honda-Accord%20%28CP%29%202008-2012.pdf)
2. [Racelogic: Acura TSX 2009–2014](https://www.racelogic.co.uk/_downloads/vbox/Vehicles/Other/Docs/Acura-TSX%20%28CU2%20CU4%29%202009-2014.pdf)
3. [Racelogic: Civic 2005–2011](https://www.racelogic.co.uk/_downloads/vbox/Vehicles/Other/Docs/Honda-Civic%202005-2011.pdf)
4. [Запис CAN з Civic 2008, Hackaday](https://hackaday.io/project/2106/logs)
5. [Racelogic: Civic 2011–2015](https://www.racelogic.co.uk/_downloads/vbox/Vehicles/Other/Docs/Honda-Civic%202011-2015.pdf)
6. [Racelogic: Accord 2012–2017](https://www.racelogic.co.uk/_downloads/vbox/Vehicles/Other/Docs/Honda-Accord%20%28CR%29%202012-2017.pdf)
7. [Racelogic: CR-V 2012–2016](https://www.racelogic.co.uk/_downloads/vbox/Vehicles/Other/Docs/Honda-CRV%202012-2016.pdf)
8. [Racelogic: Civic 2016–2021](https://www.racelogic.co.uk/_downloads/vbox/Vehicles/Other/Docs/Honda-Civic%202016-2021.pdf)
9. [Racelogic: CR-V від 2017](https://www.racelogic.co.uk/_downloads/vbox/Vehicles/Other/Docs/Honda-CR-V%202017-.pdf)
10. [opendbc, схеми CAN для Honda](https://github.com/commaai/opendbc/tree/master/opendbc/dbc/generator/honda)
11. [Racelogic: Accord від 2018](https://www.racelogic.co.uk/_downloads/vbox/Vehicles/Other/Docs/Honda-Accord%20%28CV1%202%203%29%202018-.pdf)
12. [Сигнали Civic Type R FL5](https://github.com/Caldis/fl5-can-signals)

---

# Compatible cars

As of 31 December 2026 the app has been tested on one car only: a **2011 Honda Accord 2.4**. The rest of this list comes from public CAN databases, so it is an estimate, not a promise.

## Without the CAN bus

The app works in any car, but roughly:

| | With CAN | Without CAN |
|---|---|---|
| Checking whether GPS can be trusted | yes | yes |
| Sending the position to Google Maps | yes | yes |
| Speed | from the car | chosen by hand |
| Direction | car and phone | phone only, so it must be firmly mounted |
| Road matching | yes, all of Ukraine | no |

Without CAN you need to correct the position often with **I'm here**.

## With the CAN bus

The profile for the 2011 Honda Accord is built into the app. Another car needs [its own profile](AI_CAR_SETUP.md), which holds the IDs and format of its signals. "Needs work" means that some signals have to be found anew.

| Car | Estimate | What is known |
|---|---|---|
| Honda Accord 2011, 2.4 | ✅ Tested | All four signals work |
| Other Honda Accord 2008–2012, Acura TSX 2009–2014 | 🟢 Likely | Same generation; CAN on OBD-II at 500 kbit/s [[1]](#джерела) [[2]](#джерела) |
| Honda Civic 2006–2011 | 🟡 Possible | CAN on OBD-II [[3]](#джерела); a 2008 Civic shows the same speed ID `0x158` and 8 more IDs found on the 2011 Accord [[4]](#джерела) |
| Honda Civic 2011–2015, Accord 2012–2017, CR-V 2012–2016 | 🟡 Possible, needs work | Wheel speeds available on OBD-II [[5]](#джерела) [[6]](#джерела) [[7]](#джерела), IDs not compared |
| Honda Civic 2016–2021, CR-V 2017–2022 | 🟡 Possible, needs work | CAN on OBD-II [[8]](#джерела) [[9]](#джерела); speed and wheels in the 2011 Accord format [[10]](#джерела), gear mostly has another ID |
| Acura RDX 2016–2018 | 🟡 Possible, needs work | Speed, wheels and gear in the same format [[10]](#джерела); not checked whether they reach OBD-II |
| Honda CR-V 2015–2016, Fit/Jazz 2018–2020, HR-V 2019–2022, Pilot 2016–2022, Odyssey 2018–2020, Ridgeline from 2017, Acura ILX 2016–2019 | 🟡 Possible, needs work | Speed and wheels in the same format [[10]](#джерела); not checked whether they reach OBD-II (for the CR-V, see [[7]](#джерела)) |
| Honda Accord 2018–2022 | 🟠 Unlikely through OBD-II | Racelogic connects elsewhere, in the driver's footwell [[11]](#джерела) |
| Hondas with CAN FD (for example Accord and CR-V from 2023) | 🔴 Not supported | The app and adapter handle classic CAN only |
| Honda Civic Type R (FL5) | 🔴 No | On the car that was checked, the needed messages do not reach OBD-II [[12]](#джерела) |
| Other makes | ⚪ Unknown | None tested. If the car broadcasts its speed on OBD-II over classic CAN, its own profile may be enough |

## Signals needed

| Signal | CAN ID on the 2011 Accord | If it is missing |
|---|---|---|
| Speed | `0x158` | Speed has to be chosen by hand and road matching is off |
| Wheel speeds | `0x1D0` | Stops are detected less reliably |
| Yaw rate | `0x097` | Direction comes from the phone's gyroscope only |
| Gear | `0x188` | Reversing is counted as driving forward |

`0x097` is in none of opendbc's Honda files, so it is the least certain one on other models. The gear signal was decoded on an automatic; a manual probably does not have it.

**Careful:** another car may use the same ID for something else. Treat the first drive as a test, not as navigation.

## What else you need

- A phone with Android 10 or newer and USB OTG. Tested only on a Samsung Galaxy S24.
- A CANable Pro adapter with candleLight firmware, in listen-only mode.
- OBD-II pins 6 (CAN-H), 14 (CAN-L) and 4 (ground). The bus speed is usually 500 kbit/s; another one (125, 250 or 1000) can be set in the profile. The adapter's 120 ohm resistor must be off.

## How to check your car

1. Start the engine. **Do not do this with only the ignition on:** the battery can go flat quickly, especially in winter.
2. Connect the CANable to OBD-II and to the phone, and open the app. A green **Car data OK** band under the profile means that the car sends CAN. It does not show whether the profile fits.
3. Tap **START MONITORING**, then **START RECORDING**.
4. Drive for a few minutes somewhere safe: turns both ways, a few stops, a little in reverse. Do not touch the phone while driving.
5. Stop the recording. `Downloads/GNSS Resilience` should contain a `gnss_can_….log.gz` file. If it does not, the car does not send CAN to OBD-II or the adapter is wired wrongly.

An AI assistant that can run code can then look for the signals: give it [AI_CAR_SETUP.md](AI_CAR_SETUP.md).

The recordings contain your route, so do not post them publicly. The model, year, gearbox type and the `gnss_can` file are enough to check compatibility.

Sources: see [Джерела](#джерела) above.
