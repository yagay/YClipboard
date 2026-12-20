# Gboard mixed input

Opt-in, independent from clipboard and symbol swipe. Scope is verified by native class and event schema, not Gboard version number.

## APK evidence (18.8.4 arm64 split package)

- English `LatinIme` extends `AbstractIme`, not `ProcessorBasedIme`. `p(Ladat;)Z` enters `L`, builds a key request via `mgu.c`, then `mda.k` calls `Decoder.onKeyPress`.
- `LatinIme.ae(EditorInfo,Laxrg)` calls `x`, builds `Laygz` and invokes `mda.p`, which calls the native `Decoder.setRuntimeParams`. The implementation uses an independent EditorInfo descriptor with native email / URI variation for one synchronous event, then restores the actual native descriptor.
- `ajcb.c(int)` classifies punctuation/whitespace in LatinIme.L; this changes Java boundary state only, not the private JNI tokenizer. The hook is restricted to the matching structured literal event.
- Chinese `AsyncChineseProcessorBasedIme.p` first handles native special actions, then delegates to `AbstractAsyncIme.p`, which queues an `aejw` envelope. Queue acceptance is not an editor commit.
- The worker's `ProcessorBasedIme.p` reads the action selected by `adat.g()` and dispatches either a native processor message or a physical-key message (`Laema.B = 4`). Native text commit (`11`) and composing text (`5`) are separate. `ProcessorBasedIme.dM` sends the editor-start message (`2`).
- `AbstractAutoSpaceProcessor.cx` is observed at the worker message boundary. Only the Chinese processor for the current editor generation may temporarily bypass auto-space for a confirmed structured ASCII literal. The field is restored in `finally`; unknown messages, candidate composition, control actions, sensitive fields, and old editor sessions stay native. This route does not insert characters or synthesize long presses. Native long-press, swipe, and symbol-layout actions are evaluated when they produce a supported worker message; existing custom swipe dispatch is unchanged.
- Chinese upstream processing remains native. Chinese swipe editor fallback is independent and reports its own actual successful commit; it does not depend on mixed input.
- No second composing buffer; native candidate selection, deletion, cursor, and ordinary prose remain native. No input text is persisted or exported. Password and no-personalized-learning editors are excluded.

The general approach follows open IME patterns of recognizing structured tokens rather than disabling punctuation globally (e.g. HeliBoard InputLogic non-separator and automatic space handling). No upstream implementation is copied.

## Verification

The diagnostics distinguish route registration, event arrival, nonliteral/passthrough, missing editor, scoped decoder runtime updates, Java boundary and auto-space hits, native acceptance and swipe commits. Native acceptance is not proof that a whole token is one native composing span. The Chinese worker logs separate counts for message arrival, missing editor evidence, verified literal payload, and scoped auto-space bypass. They contain no entered characters. Whether each gesture reaches a supported worker event, and whether the native decoder emits an ASCII token rather than a Pinyin candidate, still requires device regression tests.

Test both ordinary and dedicated email/URL fields: example@gmail.com, https://example.org/a?q=2, user_name-2; ordinary prose, Chinese Pinyin with symbol swipe, selection/cursor moves, backspace, candidate selection, and password fields. Toggle mixed input while typing, and test symbol swipe with mixed input both off and on. The policy is default-off.
