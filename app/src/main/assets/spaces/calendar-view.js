(() => {
  const panel = document.querySelector("[data-lami-calendar]");
  if (!panel) return;

  const style = document.createElement("style");
  style.textContent = `
    :where([data-lami-calendar]) {
      margin-block: 12px;
      padding: 12px 16px;
      border: 1px solid color-mix(in srgb, currentColor 20%, transparent);
      border-radius: 12px;
      max-height: 40vh;
      overflow: auto;
    }
    :where(.lami-calendar-heading) { font-size: 1.1em; margin: 0 0 4px; }
    :where(.lami-calendar-status, .lami-calendar-note) { font-size: .9em; margin: 4px 0; white-space: pre-line; }
    :where(.lami-calendar-list) { list-style: none; padding: 0; margin: 8px 0 0; }
    :where(.lami-calendar-event) {
      padding-block: 8px;
      border-top: 1px solid color-mix(in srgb, currentColor 18%, transparent);
      overflow-wrap: anywhere;
    }
    :where(.lami-calendar-event-title) { display: block; font-weight: 600; }
    :where(.lami-calendar-event-time, .lami-calendar-event-location) { display: block; font-size: .9em; }
  `;
  document.head.prepend(style);

  function text(tag, className, value) {
    const element = document.createElement(tag);
    element.className = className;
    element.textContent = value;
    return element;
  }

  window.addEventListener("message", event => {
    if (typeof event.data !== "string") return;
    let calendar;
    try {
      calendar = JSON.parse(event.data);
    } catch (_) {
      return;
    }
    if (calendar?.type !== "lami-space-calendar" || !Array.isArray(calendar.events)) return;

    const heading = text("h2", "lami-calendar-heading", calendar.heading);
    const status = text("p", "lami-calendar-status", calendar.status);
    status.setAttribute("role", "status");
    const content = [heading, status];
    if (calendar.events.length) {
      const list = document.createElement("ul");
      list.className = "lami-calendar-list";
      for (const event of calendar.events) {
        const row = document.createElement("li");
        row.className = "lami-calendar-event";
        row.append(text("span", "lami-calendar-event-time", event.time));
        row.append(text("span", "lami-calendar-event-title", event.title));
        if (event.location) row.append(text("span", "lami-calendar-event-location", event.location));
        list.append(row);
      }
      content.push(list);
    }
    if (calendar.note) content.push(text("p", "lami-calendar-note", calendar.note));
    panel.replaceChildren(...content);
  });
})();
