import { describe, expect, it } from "vitest";
import { render, screen } from "@testing-library/react";
import RequestDescription from "./RequestDescription";

describe("RequestDescription", () => {
  it.each(["", "   \n  ", undefined])(
    "renders nothing when description is empty or whitespace (%j)",
    (description) => {
      const { container } = render(
        <RequestDescription description={description} />,
      );
      expect(container).toBeEmptyDOMElement();
    },
  );

  it("preserves single line breaks in plain text descriptions", () => {
    const { container } = render(
      <RequestDescription
        description={"Ticket: OPS-123\nReason: Backfill missing rows"}
      />,
    );

    const paragraph = container.querySelector("p");
    expect(paragraph).not.toBeNull();
    expect(paragraph?.querySelectorAll("br")).toHaveLength(1);
    expect(paragraph?.textContent).toBe(
      "Ticket: OPS-123\nReason: Backfill missing rows",
    );
  });

  it("does not double-break Markdown hard breaks", () => {
    const { container } = render(
      <RequestDescription
        description={"Line one  \nLine two\n\nLine three\\\nLine four"}
      />,
    );

    const paragraphs = container.querySelectorAll("p");
    expect(paragraphs).toHaveLength(2);
    expect(paragraphs[0].querySelectorAll("br")).toHaveLength(1);
    expect(paragraphs[1].querySelectorAll("br")).toHaveLength(1);
  });

  it("preserves line breaks inside tight list items", () => {
    const { container } = render(
      <RequestDescription
        description={"- First item\n  continued\n- Second item"}
      />,
    );

    const items = container.querySelectorAll("li");
    expect(items).toHaveLength(2);
    expect(items[0].querySelectorAll("br")).toHaveLength(1);
    expect(items[1].querySelectorAll("br")).toHaveLength(0);
  });

  it("renders markdown lists, links, blockquotes, tables, and code", () => {
    const { container } = render(
      <RequestDescription
        description={[
          "## Context",
          "",
          "See [runbook](https://example.com/runbook) and https://github.com/kviklet/kviklet/issues/433.",
          "",
          "> Approved in incident channel",
          "",
          "- Check `orders` table",
          "- Apply update",
          "",
          "| Table | Rows |",
          "| --- | --- |",
          "| orders | 14 |",
          "",
          "```sql",
          "SELECT count(*) FROM orders;",
          "```",
        ].join("\n")}
      />,
    );

    expect(screen.getByRole("heading", { name: "Context" })).toHaveClass(
      "first:mt-0",
    );

    const link = screen.getByRole("link", { name: "runbook" });
    expect(link).toHaveAttribute("href", "https://example.com/runbook");
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute("rel", "noreferrer");

    const autolink = screen.getByRole("link", { name: "#433" });
    expect(autolink).toHaveAttribute(
      "href",
      "https://github.com/kviklet/kviklet/issues/433",
    );

    expect(container.querySelector("blockquote")).toHaveTextContent(
      "Approved in incident channel",
    );

    const listItems = screen.getAllByRole("listitem");
    expect(listItems).toHaveLength(2);
    expect(listItems[0]).toHaveTextContent("Check orders table");

    expect(screen.getByRole("table")).toBeInTheDocument();
    expect(
      screen.getByRole("columnheader", { name: "Table" }),
    ).toBeInTheDocument();
    expect(screen.getByRole("cell", { name: "14" })).toBeInTheDocument();

    const inlineCode = screen.getByText("orders", { selector: "code" });
    expect(inlineCode.tagName).toBe("CODE");

    const codeBlock = screen.getByText("SELECT count(*) FROM orders;");
    expect(codeBlock.tagName).toBe("CODE");
    expect(codeBlock.parentElement?.tagName).toBe("PRE");
  });

  it("renders GFM task lists without disc bullets", () => {
    const { container } = render(
      <RequestDescription description={"- [x] Checked\n- [ ] Pending"} />,
    );

    const ul = container.querySelector("ul");
    expect(ul).toHaveClass("list-none");
    expect(ul).not.toHaveClass("list-disc");
    expect(container.querySelectorAll('input[type="checkbox"]')).toHaveLength(
      2,
    );
  });

  it("blocks remote images and escapes raw HTML tags", () => {
    const { container } = render(
      <RequestDescription
        description={
          "Restart <pod-name> and avoid <script>alert(1)</script>\n\n![tracker](https://evil.example/pixel.png)"
        }
      />,
    );

    expect(container.querySelector("script")).toBeNull();
    expect(container.querySelector("img")).toBeNull();
    expect(
      screen.getByText(
        "Restart <pod-name> and avoid <script>alert(1)</script>",
      ),
    ).toBeInTheDocument();
  });
});
