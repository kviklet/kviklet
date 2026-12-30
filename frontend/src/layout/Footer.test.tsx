import { describe, expect, it, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import type { ConfigResponse } from "../api/ConfigApi";

const mockUseConfig = vi.fn<() => { config: ConfigResponse | null }>();

vi.mock("../components/ConfigProvider", () => ({
  default: () => mockUseConfig(),
}));

import Footer from "./Footer";

describe("Footer", () => {
  it("renders nothing when config is unavailable", () => {
    mockUseConfig.mockReturnValue({ config: null });
    const { container } = render(<Footer />);
    expect(container).toBeEmptyDOMElement();
  });

  it("renders version, build date, and commit from config", () => {
    mockUseConfig.mockReturnValue({
      config: {
        version: "0.10.1",
        buildDate: "2026-12-27",
        gitCommit: "94782ba3",
      } as ConfigResponse,
    });
    render(<Footer />);

    const footer = screen.getByRole("contentinfo");
    expect(footer).toHaveTextContent("Kviklet v0.10.1");
    expect(footer).toHaveTextContent("Build: 2026-12-27");
    expect(footer).toHaveTextContent("Commit: 94782ba3");
  });
});
