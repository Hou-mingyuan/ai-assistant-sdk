import { nextTick } from "vue";
import { expect, it, vi } from "vitest";

it("keeps the lazy SDK usable for a first question after back navigation", async () => {
  document.body.innerHTML = '<div id="app"></div>';
  const question = "你好";
  const answer = "本地模拟首答";
  const transport = vi.fn(async (url: string, init?: RequestInit) => {
    if (url === "/ai-assistant/models") {
      return Response.json({
        success: true,
        models: ["demo-local"],
        defaultModel: "demo-local",
      });
    }
    if (url === "/ai-assistant/stream" && init?.method === "POST") {
      return new Response(`data: ${answer}\n\ndata: [DONE]\n\n`, {
        headers: { "Content-Type": "text/event-stream" },
      });
    }
    throw new Error("Unexpected request: " + url);
  });
  vi.stubGlobal("fetch", transport);
  vi.stubEnv("VITE_AI_ASSISTANT_BASE_URL", "/ai-assistant");
  vi.stubEnv("VITE_AI_ASSISTANT_ACCESS_TOKEN", "");
  try {
    await import("./main");
    expect(document.querySelector(".ai-assistant-wrapper")).toBeNull();
    document.querySelector<HTMLButtonElement>(".assistant-loader-fab")!.click();
    await vi.waitFor(() => {
      expect(document.querySelectorAll(".ai-footer-textarea")).toHaveLength(1);
    }, { timeout: 5000 });
    const input = document.querySelector<HTMLTextAreaElement>(".ai-footer-textarea")!;
    input.value = question;
    input.dispatchEvent(new Event("input", { bubbles: true }));
    await nextTick();

    window.dispatchEvent(new PageTransitionEvent("pagehide", { persisted: true }));
    window.dispatchEvent(new PageTransitionEvent("pageshow", { persisted: true }));
    expect(document.querySelector(".ai-footer-textarea")).toBe(input);
    document.querySelector<HTMLButtonElement>(".ai-send")!.click();
    await vi.waitFor(() => {
      expect(document.querySelector(".ai-assistant-wrapper")?.textContent).toContain(answer);
    });
    const posts = transport.mock.calls.filter(([, init]) => init?.method === "POST");
    expect(posts).toHaveLength(1);
    expect(posts[0]![0]).toBe("/ai-assistant/stream");
    expect(JSON.parse(String(posts[0]![1]?.body))).toMatchObject({ text: question });

    window.dispatchEvent(new PageTransitionEvent("pagehide"));
    expect(document.querySelector("[data-ai-assistant-auto-mount]")).toBeNull();
  } finally {
    document.body.replaceChildren();
    vi.unstubAllEnvs();
    vi.unstubAllGlobals();
  }
}, 12000);
