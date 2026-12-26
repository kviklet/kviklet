import { describe, expect, it } from "vitest";
import { render, screen } from "@testing-library/react";
import RequestDescription from "./RequestDescription";

describe("RequestDescription", () => {
  it("renders nothing when description is empty or whitespace", () => {
    const { container: emptyContainer } = render(
      <RequestDescription description="" />,
    );
    expect(emptyContainer).toBeEmptyDOMElement();

    const { container: whitespaceContainer } = render(
      <RequestDescription description={"   \n  "} />,
    );
    expect(whitespaceContainer).toBeEmptyDOMElement();

    const { container: undefinedContainer } = render(
      <RequestDescription description={undefined} />,
    );
    expect(undefinedContainer).toBeEmptyDOMElement();
  });

  it("preserves single line breaks in plain text descriptions", () => {
    render(
      <RequestDescription
        description={"Ticket: OPS-123\nReason: Backfill missing rows"}
      />,
    );

    const paragraph = screen.getByText(/Ticket: OPS-123/);
    expect(paragraph.tagName).toBe("P");
    expect(paragraph).toHaveClass("whitespace-pre-wrap");
    expect(paragraph.textContent).toBe(
      "Ticket: OPS-123\nReason: Backfill missing rows",
    );
  });

  it("renders markdown lists, links, inline code, and code blocks", () => {
    render(
      <RequestDescription
        description={[
          "## Context",
          "",
          "See [runbook](https://example.com/runbook) for details.",
          "",
          "- Check `orders` table",
          "- Apply update",
          "",
          "```sql",
          "SELECT count(*) FROM orders;",
          "```",
        ].join("\n")}
      />,
    );

    expect(
      screen.getByRole("heading", { name: "Context" }),
    ).toBeInTheDocument();

    const link = screen.getByRole("link", { name: "runbook" });
    expect(link).toHaveAttribute("href", "https://example.com/runbook");
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute("rel", "noreferrer");

    const listItems = screen.getAllByRole("listitem");
    expect(listItems).toHaveLength(2);
    expect(listItems[0]).toHaveTextContent("Check orders table");
    expect(listItems[1]).toHaveTextContent("Apply update");

    const inlineCode = screen.getByText("orders");
    expect(inlineCode.tagName).toBe("CODE");

    const codeBlock = screen.getByText("SELECT count(*) FROM orders;");
    expect(codeBlock.tagName).toBe("CODE");
    expect(codeBlock.parentElement?.tagName).toBe("PRE");
  });

  it("escapes raw HTML tags instead of injecting or dropping them", () => {
    const { container } = render(
      <RequestDescription description="Restart <pod-name> and avoid <script>alert(1)</script>" />,
    );

    expect(container.querySelector("script")).toBeNull();
    expect(
      screen.getByText(
        "Restart <pod-name> and avoid <script>alert(1)</script>",
      ),
    ).toBeInTheDocument();
  });
});
