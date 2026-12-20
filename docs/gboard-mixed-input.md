# Gboard mixed input

Opt-in, independent from clipboard and symbol swipe. Scope is verified by native class and event schema, not Gboard version number.

## APK evidence (18.8.4 arm64 split package)

- English `LatinIme` extends `AbstractIme`, not `ProcessorBasedIme`. `p(Ladat;)Z` enters `L`, builds a key request via `mgu.c`, then `mda.k` calls `Decoder.onKeyPress`.
- `LatinIme.ae(EditorInfo,Laxrg)` calls `x`, builds `Laygz` and invokes `mda.p`, which calls the native `Decoder.setRuntimeParams`. The implementation uses an independent EditorInfo descriptor with native email / URI variation for one synchronous event, then restores the actual native descriptor.
- `ajcb.c(int)` classifies punctuation/whitespace in LatinIme.L; this changes Java boundary state only, not the private JNI tokenizer. The hook is restricted to the matching structured literal event.
- `AbstractAutoSpaceProcessor.cx(Laema)` consults its enabled field before emitting space events. Bypass is scoped to the active synchronous literal event, with restoration in finally.
- Chinese upstream processing remains native. Chinese swipe editor fallback is independent and reports its own actual successful commit; it does not depend on mixed input.
- No second composing buffer; native candidate selection, deletion, cursor, and ordinary prose remain native. No input text is persisted or exported. Password and no-personalized-learning editors are excluded.

The general approach follows open IME patterns of recognizing structured tokens rather than disabling punctuation globally (e.g. HeliBoard InputLogic non-separator and automatic space handling). No upstream implementation is copied.

## Verification

The diagnostics distinguish route registration, event arrival, nonliteral/passthrough, missing editor, scoped decoder runtime updates, Java boundary and auto-space hits, native acceptance and swipe commits. Native acceptance is not proof that a whole token is one native composing span. JNI decoding behavior and asynchronous Chinese processing require device regression tests.

Test both ordinary and dedicated email/URL fields: example@gmail.com, https://example.org/a?q=2, user_name-2; ordinary prose, Chinese Pinyin with symbol swipe, selection/cursor moves, backspace, candidate selection, and password fields. Toggle mixed input while typing, and test symbol swipe with mixed input both off and on. The policy is default-off.
