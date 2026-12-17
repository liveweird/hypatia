import MarkedText from "./MarkedText";

/**
 * A name or a path as it is: hiding characters marked, a break after a dot or an underscore, and isolated from the text around it
 * (`bdi`), so that nothing in it can reorder what is beside it.
 */
export default function MarkedName({ text }: { text: string }) {
  return (
    <bdi>
      <MarkedText text={text} breaks />
    </bdi>
  );
}
