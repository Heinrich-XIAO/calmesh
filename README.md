# CalMesh

An Android app that keeps Samsung Calendar and any number of Google calendars in step. Add, move, rename or delete an event in one calendar and the others follow.

It works on the phone's own calendar database, where Android already keeps every signed-in account. It needs no Google API key, no server and no admin approval. Android's normal account sync uploads the changes.

## Install

With [Obtainium](https://github.com/ImranR98/Obtainium) on the phone, scan this or open the [add link](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/Heinrich-XIAO/calmesh).

<img src="obtainium-qr.png" width="240" alt="QR code that adds CalMesh to Obtainium">

## Behaviour

- Events from yesterday onwards are copied. Older events are left alone.
- Repeating events stay repeating, including cancelled and changed occurrences.
- Events with guests, or that someone else owns, are copied but never edited or deleted, because that could email people. Edits to their copies are undone.
- In account calendars, a new repeating copy first appears without its cancelled or changed occurrences. They follow once the account has uploaded the series. Android hides most of a series otherwise.
- A calendar can show its copies as "Busy". This starts on for accounts that are not gmail.com.
- Copies have no reminders, so each event only rings once.
- If more than 10 events vanish at once, their copies are kept until you confirm.
- "Remove all copies" deletes what the app made and leaves originals.

## Code

- `Model.kt` holds the types. `Planner.kt` decides what to write and has no Android code. `Engine.kt` carries the plan out.
- `CalendarStore.kt` talks to the calendar provider. `Sync.kt` has storage and the background job. `MainActivity.kt` is the screen.

## Build and test

```sh
gradle testDebugUnitTest                # sync rules, plus 3,000 random histories
gradle assembleRelease                  # app/build/outputs/apk/release/app-release.apk
gradle :testaccount:assembleDebug       # helper that signs a fake account in on the emulator
tools/emulator-test.py emulator-5556    # end to end, with both APKs installed; erases that emulator's calendars
```

`local.properties` must point `sdk.dir` at an Android SDK with platform 35.

The approach of linking copies in a table and syncing on calendar changes follows [CalSync](https://github.com/henriquecouto/calendar-sync), which syncs one way between two calendars. No code is shared.
