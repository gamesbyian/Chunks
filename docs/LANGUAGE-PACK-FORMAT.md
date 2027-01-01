# Language pack format

A language pack is one UTF-8 JSON file that translates the text of Chunks. Anyone can make one, for a language, a dialect, an invented language or a tone of voice. Nobody has to approve it. Chunks checks a pack on the device, without a network, and never runs anything from it.

This page describes the format. [LANGUAGE-PACKS.md](LANGUAGE-PACKS.md) holds the requirements, and the code is in `app/src/main/java/io/github/gamesbyian/chunks/l10n/`.

## Make a pack

1. In Chunks, open Options > Appearance & accessibility > Language > Make a translation template, and choose one or more parts. The template holds the English text, the notes and an empty translation for each message.
2. Fill in `messages`. A pack does not have to be complete: Chunks shows English for the rest.
3. Import the file on the same screen, check the language name, and choose Install and use.

"Make a language pack with your AI" on the same screen hands one part to an assistant of your choice. A second file for the same language adds to the first one, unless you choose to remove its other translations first.

## The file

```json
{
  "format": "chunks-language-pack",
  "schema": 1,
  "catalog": "en-4f2a90c1",
  "packVersion": "1",
  "language": {"name": "Español", "tag": "es", "direction": "ltr"},
  "messages": {
    "common.cancel": "Cancelar",
    "example.count": "{count, plural, one {# archivo} other {# archivos}}"
  }
}
```

| Member | Meaning |
| --- | --- |
| `format`, `schema` | Always these values. Any other schema is refused. |
| `catalog` | The catalog version that the translator used. It is information only: packs for older and newer versions work. |
| `packVersion` | Your own version, shown in the list. |
| `language.name` | The language's own name, up to 60 characters. It can be empty; the person confirms or enters it on import. |
| `language.tag` | A BCP 47 tag such as `pt-BR`, or empty. It selects plural rules and number formats. |
| `language.direction` | `ltr`, `rtl` or empty. If it is empty, Chunks decides by the tag and the letters. |
| `language.id` | Written by Chunks for a language without a tag, such as `x-grymmish-1a2b3c`, so that an update finds the installed pack. |
| `messages` | Message id to text, up to 8000 characters each. Leave a message out, or leave it empty, to show English. |
| `instructions`, `example`, `source`, `about` | Only in templates. Import ignores them. |

Limits: 12 MiB for one file, 24 installed packs. Repeated member names, unknown members, control characters and characters that force a text direction are refused.

## Message text

- Text whose English has no parameter is used exactly as written.
- `{name}` is filled in by Chunks. Keep every name. You can move it, and use it more than once. One rendering may show at most 16 values, or four times as many as the English if that is more.
- `{n, plural, one {# file} other {# files}}` chooses by number, with the categories of the language: `zero`, `one`, `two`, `few`, `many`, `other`, or an exact number such as `=0`. `other` is required. `#` is the number.
- `{flag, select, yes {text} other {}}` chooses by a word. Keep the words that are there. `other` is required.
- In a message with parameters, put literal braces and `#` in single quotes, and write a single quote twice when it stands before one of these.

Chunks refuses the whole file if one message is damaged, and lists each problem with its id. An unknown id is not an error: it can belong to another version.

## Which language is it?

Chunks compares common words with those of the languages it knows. It only suggests a name. If the file says one language and the words look like another, Chunks says so. The person decides, and an unknown or invented language is always allowed.

## For developers

- Never decide anything by a message: compare a type or a code instead. A note that is saved keeps `Message.english` and is shown with `savedNoteText`. The catalog tool refuses comparisons with a message.
- Write all app text as `tr("area.id", "English text with {name}", value)`, or `message(...)` for a value that is made once. A value that contains such text and is kept needs `by localized { }`.
- An id keeps its meaning for good. Correct wording under the same id; give a new meaning a new id.
- Never pass text for a protocol, file, log or comparison through `tr`.
- After a change of text, run `python3 tools/build_language_catalog.py`. `--check` fails when the catalog is out of date.
