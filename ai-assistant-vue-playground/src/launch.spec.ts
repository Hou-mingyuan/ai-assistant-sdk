import { mount, flushPromises } from "@vue/test-utils";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { nextTick } from "vue";
import App from "./App.vue";

const launcher = {
  openDraft: vi.fn(async () => true),
  openKnowledgeDraft: vi.fn(async () => true),
  preload: vi.fn(async () => true),
  open: vi.fn(async () => true),
  close: vi.fn(),
  destroy: vi.fn(),
};
function setup() {
  return mount(App, {
    props: { launcher },
    attachTo: document.body,
    global: { stubs: { ColorThemeSwitcher: true, CommandPalette: true } },
  });
}
beforeEach(() => {
  vi.useFakeTimers();
  vi.clearAllMocks();
  vi.stubGlobal(
    "fetch",
    vi.fn(async () => Response.json({ success: true, status: "running" })),
  );
});
afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
  delete document.body.dataset.playgroundRoute;
});

it("waits for pointer intent and never opens or submits when only preparing", async () => {
  const app = setup();
  try {
    const trigger = app.get(".assistant-loader-fab");
    await trigger.trigger("pointerenter", { pointerType: "mouse" });
    await vi.advanceTimersByTimeAsync(75);
    await trigger.trigger("pointerleave");
    await vi.advanceTimersByTimeAsync(200);
    expect(launcher.preload).not.toHaveBeenCalled();
    await trigger.trigger("pointerenter", { pointerType: "touch" });
    await vi.advanceTimersByTimeAsync(200);
    expect(launcher.preload).not.toHaveBeenCalled();
    await trigger.trigger("pointerenter", { pointerType: "mouse" });
    await vi.advanceTimersByTimeAsync(150);
    expect(launcher.preload).toHaveBeenCalledTimes(1);
    expect(launcher.open).not.toHaveBeenCalled();
  } finally {
    app.unmount();
  }
});

it("respects data saver on a deliberate hover", async () => {
  const old = Object.getOwnPropertyDescriptor(navigator, "connection");
  Object.defineProperty(navigator, "connection", {
    configurable: true,
    value: { saveData: true },
  });
  const app = setup();
  try {
    const trigger = app.get(".assistant-loader-fab");
    await trigger.trigger("pointerenter", { pointerType: "mouse" });
    await vi.advanceTimersByTimeAsync(200);
    expect(launcher.preload).not.toHaveBeenCalled();
    await trigger.trigger("click");
    expect(launcher.open).toHaveBeenCalledTimes(1);
  } finally {
    app.unmount();
    if (old) Object.defineProperty(navigator, "connection", old);
    else Reflect.deleteProperty(navigator, "connection");
  }
});

it.each(["keyboard", "pointer"])(
  "cancels a slow launch via %s and ignores a late success",
  async (method) => {
    let finish!: (value: boolean) => void;
    launcher.open.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          finish = resolve;
        }),
    );
    const app = setup();
    try {
      const trigger = app.get(".assistant-loader-fab");
      await trigger.trigger("click");
      expect(trigger.attributes("aria-busy")).toBe("true");
      await vi.advanceTimersByTimeAsync(220);
      expect(app.find(".assistant-launch-status").exists()).toBe(false);
      await vi.advanceTimersByTimeAsync(150);
      const status = app.get(".assistant-launch-status");
      expect(status.text()).toContain("取消");
      window.dispatchEvent(
        new KeyboardEvent("keydown", { key: "Escape", isComposing: true }),
      );
      expect(launcher.close).not.toHaveBeenCalled();
      if (method === "keyboard")
        window.dispatchEvent(
          new KeyboardEvent("keydown", { key: "Escape", cancelable: true }),
        );
      else await status.get("button").trigger("click");
      await nextTick();
      expect(launcher.close).toHaveBeenCalledOnce();
      expect(app.find(".assistant-launch-status").exists()).toBe(false);
      expect(document.activeElement).toBe(trigger.element);
      finish(true);
      await flushPromises();
      expect(app.get(".assistant-loader-fab").attributes("aria-busy")).toBe(
        "false",
      );
      await trigger.trigger("click");
      await flushPromises();
      expect(app.find(".assistant-loader-fab").exists()).toBe(false);
      expect(launcher.open).toHaveBeenCalledTimes(2);
    } finally {
      app.unmount();
    }
  },
);

it("shows a retry without leaking a loader error and disposes the controller", async () => {
  launcher.open.mockRejectedValueOnce(
    new Error("internal URL - synthetic credential"),
  );
  const app = setup();
  try {
    await app.get(".assistant-loader-fab").trigger("click");
    await flushPromises();
    const status = app.get(".assistant-launch-status");
    expect(status.text()).toContain("暂时无法打开");
    expect(status.text()).not.toContain("credential");
    await status.get("button").trigger("click");
    await flushPromises();
    expect(app.find(".assistant-loader-fab").exists()).toBe(false);
    expect(launcher.open).toHaveBeenCalledTimes(2);
  } finally {
    app.unmount();
  }
  expect(launcher.destroy).toHaveBeenCalledOnce();
});

it("allows dismissing the error without retrying or focusing a hidden control", async () => {
  launcher.open.mockResolvedValueOnce(false);
  const app = setup();
  try {
    await app.get(".assistant-loader-fab").trigger("click");
    await flushPromises();
    await app.get(".dismiss-launch-error").trigger("click");
    expect(app.find(".assistant-launch-status").exists()).toBe(false);
    expect(document.activeElement).toBe(
      app.get(".assistant-loader-fab").element,
    );
    expect(launcher.open).toHaveBeenCalledOnce();
  } finally {
    app.unmount();
  }
});

it("offers a safe way back to the draft after a repeated error", async () => {
  launcher.open.mockResolvedValueOnce(false).mockResolvedValueOnce(false);
  const app = setup();
  try {
    await app.get(".assistant-loader-fab").trigger("click");
    await flushPromises();
    expect(app.find("[data-assistant-reload]").exists()).toBe(false);
    await app.get(".assistant-launch-status button").trigger("click");
    await flushPromises();
    const warning = app.get(".needs-reload");
    expect(warning.text()).toContain("未保存");
    expect(warning.get("[data-assistant-reload]").text()).toBe("确认刷新");
    await warning.get("button").trigger("click");
    expect(app.find(".needs-reload").exists()).toBe(false);
    expect(launcher.open).toHaveBeenCalledTimes(2);
    expect(document.activeElement).toBe(
      app.get(".assistant-loader-fab").element,
    );
  } finally {
    app.unmount();
  }
});
