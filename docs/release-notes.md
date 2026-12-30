# Release notes for Base and modules

The Base updater and Module Center read release notes from OTA metadata.
The UI works with the same metadata for every module ID. Keep Base notes
focused on the host; describe module behavior in that module’s notes.

## Authoring

- **Base:** write the notes object to
  [`app/src/main/assets/dexadvanced/base-release-notes.json`](../app/src/main/assets/dexadvanced/base-release-notes.json).
  Set `version` to `hostVersionName`. The APK includes these notes for offline
  use after an upgrade. The catalog publisher copies them to the build catalog
  and its channel pointer.
- **Module:** add `releaseNotes` to the module’s `module.json`. Set `version`
  to the new logical module version. The same notes go into the split APK, the
  Base catalog’s module entry, and the module-only index entry. Adding notes
  for the next compatible module version does not require rebuilding Base.
- Supply Vietnamese (`vi`) and English (`en`) with every new release. Use
  `features`, `fixes`, and `improvements` for verified user-facing changes;
  use an empty list for a category with no changes. Use the intended release
  date in ISO `YYYY-MM-DD` form. Keep entries short and within the catalog’s
  metadata size limits. Do not backfill an older version with guesses.

```json
{
  "version": "1.2.0",
  "releaseDate": "2026-12-17",
  "translations": {
    "en": {
      "features": ["Show the saved display profile."],
      "fixes": [],
      "improvements": []
    },
    "vi": {
      "features": ["Hiển thị cấu hình màn hình đã lưu."],
      "fixes": [],
      "improvements": []
    }
  }
}
```

Additional BCP 47 locale tags can be added without a schema change. The app
tries the active locale, its language, and then English. Older metadata with
no `releaseNotes` is valid; the UI shows that no notes are available.

Release notes are optional metadata for readers. They do not participate in
version selection, APK authorization, or module compatibility checks.

## Public GitHub Releases

Public GitHub Release titles and bodies are English-only for Stable releases
and prereleases. The publisher renders only the verified `translations.en`
from the accepted Base catalog. Any manually authored
`docs/releases/<version>.md` fallback must also be English-only. This policy does
not remove or change Vietnamese or other translations in the bundled APKs,
OTA catalogs or module indexes; the app continues to display localized notes.

## Installed versions, offers, and history

The app records notes by Base or module ID, logical version, and build ID
(Base) or APK digest (module). It obtains the installed version from the
running Base or the installed split and can read the notes embedded there.
Caching an offer does not change that installed version. If installation fails
or is cancelled, the app still shows notes for the installed release.

Notes seen in verified catalogs or bundled with installed APKs stay available
offline. A newer offer has a separate view and uses the existing visibility and
version rules. When Experimental Mode is off, preview history is hidden; the
currently installed preview can still show its own information.
