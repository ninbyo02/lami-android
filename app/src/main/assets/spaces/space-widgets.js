(() => {
  const clocks = document.querySelectorAll("time[data-lami-clock]");
  if (clocks.length) {
    function updateClocks() {
      const now = new Date();
      const text = now.toLocaleTimeString();
      for (const clock of clocks) {
        clock.dateTime = now.toISOString();
        clock.textContent = text;
      }
    }
    updateClocks();
    setInterval(updateClocks, 1000);
    document.addEventListener("visibilitychange", updateClocks);
  }

  const weather = document.querySelector("[data-lami-weather]");
  if (!weather) return;

  function append(tag, className, value) {
    const element = document.createElement(tag);
    element.className = className;
    element.textContent = value;
    weather.append(element);
  }

  window.addEventListener("message", event => {
    if (typeof event.data !== "string") return;
    let payload;
    try {
      payload = JSON.parse(event.data);
    } catch (_) {
      return;
    }
    if (payload?.type !== "lami-space-weather" || !Array.isArray(payload.details)) return;
    weather.replaceChildren();
    weather.dataset.lamiWeatherState = payload.state;
    append("h2", "lami-weather-heading", payload.heading);
    for (const detail of payload.details) append("p", "lami-weather-detail", detail);
    if (payload.status) append("p", "lami-weather-status", payload.status);
  });
})();
