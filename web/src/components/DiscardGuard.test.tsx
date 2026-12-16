import { useState } from "react";
import { describe, expect, test } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MantineProvider } from "@mantine/core";
import { createMemoryRouter, Link, RouterProvider, useNavigate } from "react-router-dom";
import DiscardGuard from "./DiscardGuard";

function Form() {
  const navigate = useNavigate();
  const [text, setText] = useState("");
  return (
    <>
      <input aria-label="Text" value={text} onChange={(event) => setText(event.currentTarget.value)} />
      <Link to="/other">Elsewhere</Link>
      <Link to="/form?tab=2">Same page</Link>
      <button onClick={() => void navigate("/other", { replace: true })}>Saved</button>
      <DiscardGuard dirty={text !== ""} />
    </>
  );
}

function renderForm() {
  const router = createMemoryRouter(
    [
      { path: "/start", element: <p>the start</p> },
      { path: "/form", element: <Form /> },
      { path: "/other", element: <p>the other page</p> },
    ],
    { initialEntries: ["/start", "/form"] },
  );
  render(
    <MantineProvider env="test" theme={{ respectReducedMotion: true }}>
      <RouterProvider router={router} />
    </MantineProvider>,
  );
  return router;
}

describe("DiscardGuard", () => {
  test("a link away from typed text is held: keep editing keeps it, discard follows the link", async () => {
    const user = userEvent.setup();
    const router = renderForm();
    await user.type(screen.getByRole("textbox", { name: "Text" }), "typed");

    await user.click(screen.getByRole("link", { name: "Elsewhere" }));
    expect(await screen.findByRole("dialog", { name: "Discard changes?" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Keep editing" }));
    expect(router.state.location.pathname).toBe("/form");
    expect(screen.getByRole("textbox", { name: "Text" })).toHaveValue("typed");

    await user.click(screen.getByRole("link", { name: "Elsewhere" }));
    await user.click(await screen.findByRole("button", { name: "Discard" }));
    expect(await screen.findByText("the other page")).toBeInTheDocument();
  });

  test("the back button is held too", async () => {
    const user = userEvent.setup();
    const router = renderForm();
    await user.type(screen.getByRole("textbox", { name: "Text" }), "typed");

    void router.navigate(-1);

    expect(await screen.findByRole("dialog", { name: "Discard changes?" })).toBeInTheDocument();
    expect(router.state.location.pathname).toBe("/form");
  });

  test("nothing typed, the same page, and the app's own redirect pass", async () => {
    const user = userEvent.setup();
    const router = renderForm();
    await user.type(screen.getByRole("textbox", { name: "Text" }), "typed");
    await user.click(screen.getByRole("link", { name: "Same page" }));
    expect(router.state.location.search).toBe("?tab=2");
    await user.click(screen.getByRole("button", { name: "Saved" }));
    expect(await screen.findByText("the other page")).toBeInTheDocument();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  test("an untouched form never asks", async () => {
    const user = userEvent.setup();
    renderForm();
    await user.click(screen.getByRole("link", { name: "Elsewhere" }));
    expect(await screen.findByText("the other page")).toBeInTheDocument();
  });
});
