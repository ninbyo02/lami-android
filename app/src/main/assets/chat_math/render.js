"use strict";

const message = document.getElementById("lami-message");
const formulas = new Map();
const formulaCacheLimit = 256 * 1024;
const preparedFragments = new Map();
const preparedMarkupLimit = 128 * 1024;
let cachedCharacters = 0;
let preparedCharacters = 0;
let preparationStarted = false;
let page = 0;
let displayBlocks = [];
let frame = 0;
let measuredWidth = 0;
let reportedHeight = 0;
let renderedMarkdown = null;
let renderedFontSize = 0;

function formulaKey(tex, displayMode) {
    return (displayMode ? "display:" : "inline:") + tex;
}

function formulaMarkup(tex, displayMode) {
    const key = formulaKey(tex, displayMode);
    const cached = formulas.get(key);
    if (cached !== undefined) return cached;
    try {
        const html = katex.renderToString(tex, {
            displayMode,
            throwOnError: true,
            trust: false,
            strict: "ignore",
            maxExpand: 200,
            maxSize: 20
        });
        const size = key.length + html.length;
        if (size <= formulaCacheLimit) {
            while (formulas.size >= 64 || cachedCharacters + size > formulaCacheLimit) {
                const [oldKey, oldHtml] = formulas.entries().next().value;
                cachedCharacters -= oldKey.length + oldHtml.length;
                formulas.delete(oldKey);
            }
            formulas.set(key, html);
            cachedCharacters += size;
        }
        return html;
    } catch {
        return null;
    }
}

function typeset(formula) {
    const displayMode = formula.classList.contains("math-block");
    const tex = formula.dataset.tex;
    const key = formulaKey(tex, displayMode);
    const prepared = preparedFragments.get(key);
    if (prepared) {
        formula.replaceChildren(prepared);
        preparedFragments.delete(key);
    } else {
        const html = formulaMarkup(tex, displayMode);
        if (html === null) return null;
        formula.innerHTML = html;
    }
    return displayMode ? formula.querySelector(".katex") : null;
}

function fitDisplayBlocks() {
    for (const { math } of displayBlocks) math.style.fontSize = "";
    // Read every natural width before writing styles so layout is computed once for the batch.
    const sizes = displayBlocks.map(({ block, math }) => {
        const width = block.clientWidth;
        const naturalWidth = block.scrollWidth;
        if (!width || naturalWidth <= width) return "";
        const fontSize = parseFloat(getComputedStyle(math).fontSize);
        return (fontSize * Math.max(0.82, width / naturalWidth)) + "px";
    });
    displayBlocks.forEach(({ math }, index) => { math.style.fontSize = sizes[index]; });
}

function measureLayout() {
    if (!page) return;
    const width = message.clientWidth;
    if (!width) return;
    if (measuredWidth !== width) {
        measuredWidth = width;
        fitDisplayBlocks();
    }
    const height = Math.ceil(message.getBoundingClientRect().height);
    if (height !== reportedHeight && document.fonts.status !== "loading") {
        reportedHeight = height;
        window.LamiMath.resize(page, height);
    }
}

function scheduleLayout() {
    if (frame) return;
    frame = requestAnimationFrame(() => {
        frame = 0;
        measureLayout();
    });
}

function replaceMarkdown(markdown, fragment) {
    if (!fragment) {
        const template = document.createElement("template");
        template.innerHTML = markdown;
        fragment = template.content;
    }
    displayBlocks = [];
    for (const block of fragment.querySelectorAll("[data-tex]")) {
        const math = typeset(block);
        if (math) displayBlocks.push({ block, math });
    }
    message.replaceChildren(fragment);
    renderedMarkdown = markdown;
    measuredWidth = 0;
}

window.prepareLamiMath = (batch) => {
    if (!preparationStarted) {
        preparationStarted = true;
        // Activate the common math faces while the spare renderer is detached.
        for (const font of ["16px KaTeX_Main", "italic 16px KaTeX_Math", "16px KaTeX_Size1", "16px KaTeX_Size2"]) {
            document.fonts.load(font).catch(() => {});
        }
    }
    for (const [tex, displayMode] of batch) {
        const key = formulaKey(tex, displayMode);
        if (preparedFragments.has(key)) continue;
        const html = formulaMarkup(tex, displayMode);
        if (html === null || preparedCharacters + html.length > preparedMarkupLimit) continue;
        const template = document.createElement("template");
        template.innerHTML = html;
        preparedFragments.set(key, template.content);
        preparedCharacters += html.length;
    }
};

window.renderLamiMath = ([revision, markdown, color, link, fontSize], initialFragment) => {
    page = revision;
    reportedHeight = 0;
    if (fontSize !== renderedFontSize) {
        renderedFontSize = fontSize;
        document.body.style.fontSize = fontSize + "px";
        measuredWidth = 0;
    }
    document.body.style.color = color;
    document.body.style.setProperty("--link", link);
    if (initialFragment || markdown !== renderedMarkdown) {
        replaceMarkdown(markdown, initialFragment);
    } else {
        resetInteractions();
    }
    preparedFragments.clear();
    preparedCharacters = 0;
    if (preparationStarted && revision === 1 && document.fonts.status === "loaded") measureLayout();
    scheduleLayout();
};

function resetInteractions() {
    window.getSelection()?.removeAllRanges();
    for (const { block } of displayBlocks) block.scrollLeft = 0;
}

window.resumeLamiMath = (revision) => {
    page = revision;
    reportedHeight = 0;
    resetInteractions();
    preparedFragments.clear();
    preparedCharacters = 0;
    scheduleLayout();
};

new ResizeObserver(scheduleLayout).observe(message);
document.fonts.addEventListener("loadingdone", () => {
    measuredWidth = 0;
    scheduleLayout();
});
const initial = document.getElementById("lami-first-page");
if (initial) {
    const { color, link, size } = initial.dataset;
    window.renderLamiMath([1, null, color, link, Number(size)], initial.content);
    initial.remove();
}
window.LamiMath.ready(page);
