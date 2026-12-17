import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import PaginationBar from "./PaginationBar";
import { renderWithProviders, screen } from "../test/render";

describe("PaginationBar", () => {
  const rowsPerPage = () => screen.getByRole("combobox", { name: "Rows per page" });

  test("offers the usual sizes", async () => {
    renderWithProviders(<PaginationBar total={100} page={1} pageSize={20} onPageChange={vi.fn()} onPageSizeChange={vi.fn()} />);
    expect(rowsPerPage()).toHaveValue("20 / page");
    await userEvent.click(rowsPerPage());
    expect(screen.getAllByRole("option").map((o) => o.textContent)).toEqual(["20 / page", "40 / page", "60 / page"]);
  });

  test("shows and offers the sizes of a list that has its own", async () => {
    const onPageSizeChange = vi.fn();
    renderWithProviders(
      <PaginationBar total={30} page={1} pageSize={10} pageSizes={[10, 20]} onPageChange={vi.fn()} onPageSizeChange={onPageSizeChange} />,
    );
    expect(rowsPerPage()).toHaveValue("10 / page");
    await userEvent.click(rowsPerPage());
    await userEvent.click(screen.getByRole("option", { name: "20 / page" }));
    expect(onPageSizeChange).toHaveBeenCalledWith(20);
  });
});
