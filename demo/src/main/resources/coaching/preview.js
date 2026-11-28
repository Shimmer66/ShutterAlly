"use strict";

const events = JSON.parse(document.getElementById("coaching-data").textContent).events;
const controls = Object.fromEntries([
  "pose", "art", "actor", "cue", "play", "previous", "next", "timeline", "time", "progress", "expression"
].map(id => [id, document.getElementById(id)]));
let index = 0;
let timer = null;

function show(nextIndex) {
  index = nextIndex;
  const screen = events[index].screen;
  controls.timeline.value = index;
  controls.pose.textContent = screen.pose;
  controls.art.src = screen.illustration;
  controls.art.alt = screen.pose;
  controls.actor.hidden = screen.role === null;
  controls.actor.textContent = screen.role || "";
  controls.cue.textContent = screen.text;
  controls.time.textContent = `${index + 1} / ${events.length}`;
  controls.progress.textContent = screen.progress;
  controls.expression.textContent = screen.expression;
  controls.previous.disabled = index === 0;
  controls.next.disabled = index === events.length - 1;
}

function pause() {
  if (timer !== null) clearTimeout(timer);
  timer = null;
  controls.play.textContent = "播放";
}

function advance() {
  if (index === events.length - 1) {
    pause();
    return;
  }
  const gap = (events[index + 1].atNs - events[index].atNs) / 1e6;
  timer = setTimeout(() => {
    timer = null;
    show(index + 1);
    advance();
  }, Math.max(100, Math.min(1200, gap)));
}

controls.play.addEventListener("click", () => {
  if (timer !== null) {
    pause();
    return;
  }
  if (index === events.length - 1) show(0);
  controls.play.textContent = "暂停";
  advance();
});
controls.previous.addEventListener("click", () => {
  pause();
  show(Math.max(0, index - 1));
});
controls.next.addEventListener("click", () => {
  pause();
  show(Math.min(events.length - 1, index + 1));
});
controls.timeline.addEventListener("input", event => {
  pause();
  show(Number(event.target.value));
});
window.addEventListener("pagehide", pause);
document.addEventListener("visibilitychange", () => {
  if (document.hidden) pause();
});
controls.timeline.max = events.length - 1;
show(0);
