import { describe, expect, test } from "vitest";
import { act, renderHook } from "@testing-library/react";
import { useTextDisclosure } from "./useTextDisclosure";

describe("useTextDisclosure", () => {
  test("a text is open and read once it was opened, and closing it again keeps it read", () => {
    const { result } = renderHook(() => useTextDisclosure());
    const row = { id: 1, text: "A long text" };
    expect(result.current.isOpen(row)).toBe(false);
    expect(result.current.wasOpened(row)).toBe(false);
    act(() => result.current.setOpen(row, true));
    expect(result.current.isOpen(row)).toBe(true);
    expect(result.current.wasOpened(row)).toBe(true);
    act(() => result.current.setOpen(row, false));
    expect(result.current.isOpen(row)).toBe(false);
    expect(result.current.wasOpened(row)).toBe(true);
  });

  test("a text the agent corrected is another text: it was not read in the form it has now", () => {
    const { result } = renderHook(() => useTextDisclosure());
    act(() => result.current.setOpen({ id: 1, text: "First" }, true));
    expect(result.current.wasOpened({ id: 1, text: "First" })).toBe(true);
    expect(result.current.wasOpened({ id: 1, text: "Corrected" })).toBe(false);
    expect(result.current.isOpen({ id: 1, text: "Corrected" })).toBe(false);
  });

  test("a correction of a link was not read once the note it replaces was written on; other rows do not mind what is there now", () => {
    const { result } = renderHook(() => useTextDisclosure());
    const current = (text: string) => ({ text, origin: null, owner: null, transformation: null, toadieOwner: null });
    const correction = { id: 1, text: "New", action: "CHANGE" as const, current: current("Old") };
    const description = { id: 2, text: "New", action: "SET" as const, current: current("Old") };
    act(() => result.current.openAll([correction, description]));
    expect(result.current.wasOpened({ ...correction, current: current("Written meanwhile") })).toBe(false);
    expect(result.current.wasOpened({ ...description, current: current("Written meanwhile") })).toBe(true);
  });

  test("so is a removal of a reference to Toadie once its note was written on, and a removal of a link does not mind", () => {
    const { result } = renderHook(() => useTextDisclosure());
    const current = (text: string) => ({ text, origin: null, owner: null, transformation: null, toadieOwner: null });
    const reference = { id: 1, text: null, kind: "REFERENCE" as const, action: "REMOVE" as const, current: current("Old") };
    const link = { id: 2, text: null, kind: "LINK" as const, action: "REMOVE" as const, current: current("Old") };
    act(() => result.current.openAll([reference, link]));
    expect(result.current.wasOpened({ ...reference, current: current("Written meanwhile") })).toBe(false);
    expect(result.current.wasOpened({ ...link, current: current("Written meanwhile") })).toBe(true);
  });

  test("openAll opens the rows it is given and no others", () => {
    const { result } = renderHook(() => useTextDisclosure());
    act(() => result.current.openAll([{ id: 1, text: "a" }, { id: 2, text: "b" }]));
    expect(result.current.isOpen({ id: 2, text: "b" })).toBe(true);
    expect(result.current.wasOpened({ id: 3, text: "c" })).toBe(false);
  });
});
