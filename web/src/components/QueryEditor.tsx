import { useEffect, useRef } from "react";
import { useComputedColorScheme } from "@mantine/core";
import { Compartment, EditorState } from "@codemirror/state";
import { EditorView, keymap, placeholder as placeholderExtension } from "@codemirror/view";
import { StreamLanguage, syntaxHighlighting, type HighlightStyle, type StreamParser } from "@codemirror/language";
import { autocompletion, closeCompletion, completionKeymap, type Completion } from "@codemirror/autocomplete";
import { setDiagnostics } from "@codemirror/lint";
import { defaultKeymap, history, historyKeymap } from "@codemirror/commands";
import { toLintDiagnostics, type QueryDiagnostic } from "../utils/queryDiagnostics";
import classes from "../theme.module.css";

/** `tabindex` says what an editable text does anyway: it takes the focus, so a long line can be scrolled to with the keyboard. */
const contentAttributes = (ariaLabel: string) =>
  EditorView.contentAttributes.of({ "aria-label": ariaLabel, "aria-multiline": "true", tabindex: "0" });

/** What a completion source answers for the text before the cursor: the replace-from offset and the options, or `null` for no suggestions. */
export type QueryCompletionResult = { from: number; options: Completion[] } | null;

/**
 * The thin CodeMirror 6 wrapper behind query bars: one `EditorView` created ONCE, over the
 * caller's `language` (a `StreamParser`, presentational highlighting only), `autocompletion`
 * wired to the caller's `completionSource` (a pure function of the text before the cursor),
 * and `@codemirror/lint`'s diagnostic markers driven by the `diagnostics` prop. Every prop that
 * can change on every render (`onChange`/`onRun`/`completionSource`) travels through a ref so
 * the view is never torn down and rebuilt. `language` and `highlightStyle` are read once at mount. Value,
 * diagnostics, theme, accessible name, and placeholder resync the existing view via effects.
 */
export default function QueryEditor({
  value,
  onChange,
  onRun,
  diagnostics,
  language,
  highlightStyle,
  completionSource,
  ariaLabel,
  placeholder,
}: {
  value: string;
  onChange: (value: string) => void;
  onRun: () => void;
  diagnostics: QueryDiagnostic[];
  language: StreamParser<unknown>;
  highlightStyle: HighlightStyle;
  completionSource: (textBeforeCursor: string) => QueryCompletionResult;
  ariaLabel: string;
  placeholder?: string;
}) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const viewRef = useRef<EditorView | null>(null);
  const onChangeRef = useRef(onChange);
  const onRunRef = useRef(onRun);
  const completionRef = useRef(completionSource);
  const themeCompartmentRef = useRef(new Compartment());
  const placeholderCompartmentRef = useRef(new Compartment());
  const attributesCompartmentRef = useRef(new Compartment());
  const colorScheme = useComputedColorScheme("light");

  // Refs are synced via an effect (never assigned during render) so the always-current
  // callbacks/completion source are readable from the long-lived extensions the mount effect below
  // builds exactly once.
  useEffect(() => {
    onChangeRef.current = onChange;
    onRunRef.current = onRun;
    completionRef.current = completionSource;
  }, [onChange, onRun, completionSource]);

  useEffect(() => {
    const themeCompartment = themeCompartmentRef.current;
    const view = new EditorView({
      state: EditorState.create({
        doc: value,
        extensions: [
          StreamLanguage.define(language),
          syntaxHighlighting(highlightStyle),
          history(),
          keymap.of([
            {
              key: "Mod-Enter",
              run: (target) => {
                closeCompletion(target);
                onRunRef.current();
                return true;
              },
            },
            ...completionKeymap,
            ...historyKeymap,
            ...defaultKeymap,
          ]),
          autocompletion({
            override: [(context) => completionRef.current(context.state.sliceDoc(0, context.pos))],
          }),
          placeholderCompartmentRef.current.of(placeholderExtension(placeholder ?? "")),
          attributesCompartmentRef.current.of(
            contentAttributes(ariaLabel),
          ),
          themeCompartment.of(EditorView.theme({}, { dark: colorScheme === "dark" })),
          EditorView.updateListener.of((update) => {
            if (update.docChanged) onChangeRef.current(update.state.doc.toString());
          }),
        ],
      }),
      parent: containerRef.current ?? undefined,
    });
    viewRef.current = view;
    return () => {
      view.destroy();
      viewRef.current = null;
    };
    // Created exactly once: value/diagnostics/theme resync via their own effects below, and
    // onChange/onRun/completionSource travel through refs — rebuilding the view on every
    // render would drop cursor position, undo history, and in-flight autocompletion.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    const view = viewRef.current;
    if (view && view.state.doc.toString() !== value) {
      view.dispatch({ changes: { from: 0, to: view.state.doc.length, insert: value } });
    }
  }, [value]);

  useEffect(() => {
    const view = viewRef.current;
    if (view) view.dispatch(setDiagnostics(view.state, toLintDiagnostics(diagnostics, value)));
  }, [diagnostics, value]);

  useEffect(() => {
    const view = viewRef.current;
    if (view) {
      view.dispatch({
        effects: themeCompartmentRef.current.reconfigure(EditorView.theme({}, { dark: colorScheme === "dark" })),
      });
    }
  }, [colorScheme]);

  useEffect(() => {
    const view = viewRef.current;
    if (view) {
      view.dispatch({
        effects: [
          placeholderCompartmentRef.current.reconfigure(placeholderExtension(placeholder ?? "")),
          attributesCompartmentRef.current.reconfigure(
            contentAttributes(ariaLabel),
          ),
        ],
      });
    }
  }, [ariaLabel, placeholder]);

  return <div ref={containerRef} className={classes.queryEditor} />;
}
