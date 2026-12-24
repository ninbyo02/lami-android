window.addEventListener("message", async event => {
  const port = event.ports[0];
  if (!port || typeof event.data !== "string") return;

  let worker;
  function finish(result) {
    port.postMessage(JSON.stringify(result));
    worker?.terminate();
    port.close();
  }
  try {
    const response = await fetch("/types.json");
    if (!response.ok) throw new Error("型定義を読み込めませんでした。");
    const libraries = await response.blob();
    worker = new Worker("/checker.js");
    worker.onmessage = event => finish(event.data);
    worker.onerror = () => finish({ error: "型検査用のファイルを読み込めませんでした。" });
    worker.postMessage({
      source: event.data,
      libraries,
      mode: window.location.hostname === "lami-code-mode-sandbox-compiler.invalid" ? "code-mode-sandbox" :
        window.location.hostname === "lami-code-mode-compiler.invalid" ? "code-mode" : "space",
    });
  } catch (error) {
    finish({ error: error.message || "型検査を開始できませんでした。" });
  }
}, { once: true });
