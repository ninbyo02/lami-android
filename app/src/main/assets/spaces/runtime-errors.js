(() => {
  const scriptUrl = new URL("/space.js", location.href).href;
  const log = console.warn.bind(console);
  let lastReport = -Infinity;

  function report(kind, message, line = 0, column = 0) {
    const now = performance.now();
    if (now - lastReport < 150) return;
    lastReport = now;
    log("LAMI_SPACE_ERROR " + JSON.stringify({ kind, message: message.slice(0, 320), line, column }));
  }

  window.addEventListener("error", event => {
    if (event instanceof ErrorEvent) {
      if (event.filename === scriptUrl) report("exception", event.message, event.lineno, event.colno);
    } else if (event.target instanceof HTMLScriptElement && event.target.src === scriptUrl) {
      report("module", "");
    }
  }, true);

  window.addEventListener("unhandledrejection", event => {
    const reason = event.reason;
    let message = "";
    if (typeof reason === "string") {
      message = reason;
    } else if (reason instanceof Error && typeof reason.message === "string") {
      message = reason.message;
    }
    report("rejection", message);
  });
})();
