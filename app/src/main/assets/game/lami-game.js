/* LAMI Game API v1. Explicit opt-in HTML games only; no Android or filesystem access. */
(() => {
  "use strict";
  const endpoint = new URL("game-api", document.currentScript.src);
  window.LamiGame = Object.freeze({
    async start({capabilities, observe, execute}) {
      if (!Array.isArray(capabilities) || typeof observe !== "function" || typeof execute !== "function")
        throw new TypeError("Invalid game adapter");
      const client = Array.from(crypto.getRandomValues(new Uint8Array(16)), x => x.toString(16).padStart(2, "0")).join("");
      const events = [];
      let stopped = false, timer, running = null;
      async function request(op, fields = {}) {
        const response = await fetch(endpoint, {
          method: "POST", headers: {"Content-Type": "application/json", "X-Lami-Game": "1"},
          body: JSON.stringify({op, client, ...fields}), cache: "no-store", credentials: "omit",
          signal: AbortSignal.timeout(5000)
        });
        if (!response.ok) throw new Error("Game API HTTP " + response.status);
        return response.json();
      }
      const hello = await request("connect", {capabilities});
      if (hello.protocol !== 1) throw new Error("Unsupported game protocol");
      function fail(error) {
        stopped = true; clearTimeout(timer);
        running?.controller.abort();
        console.warn("LAMI Game API disconnected:", error);
      }
      async function perform(action) {
        const controller = new AbortController();
        running = {id: action.id, controller};
        let status = "succeeded", result;
        try {
          result = await execute(action.name, action.arguments, controller.signal);
          if (result === null || typeof result !== "object" || Array.isArray(result)) result = {value: result ?? null};
          if (controller.signal.aborted) status = "cancelled";
        } catch (error) {
          status = controller.signal.aborted ? "cancelled" : "failed";
          result = {message: String(error).slice(0, 512)};
        }
        running = null;
        if (!stopped) {
          try { await request("complete", {id: action.id, status, result}); }
          catch (error) { fail(error); }
        }
      }
      async function poll() {
        if (stopped) return;
        try {
          const state = await observe();
          const reply = await request("poll", {observation: state, events: events.splice(0, 16)});
          if (reply.cancel && running?.id === reply.cancel) running.controller.abort();
          if (reply.action) {
            if (running) throw new Error("Concurrent command");
            void perform(reply.action);
          }
        } catch (error) { fail(error); }
        if (!stopped) timer = setTimeout(poll, 200);
      }
      void poll();
      return Object.freeze({
        emit(event) { if (!stopped && events.length < 64) events.push(event); },
        async stop() {
          stopped = true; clearTimeout(timer); running?.controller.abort();
          try { await request("disconnect"); } catch (_) { /* session may already be gone */ }
        }
      });
    }
  });
})();
