const $ = (selector) => document.querySelector(selector);

const state = {
  plants: [],
  deleted: [],
  selectedId: Number(localStorage.getItem("mizumori-selected")) || null,
  readings: null,
  demoDaysByPlant: {},
};

const encodeForm = (values) => new URLSearchParams(values).toString();

async function api(path, options = {}) {
  const response = await fetch(path, {
    ...options,
    headers: { "Content-Type": "application/x-www-form-urlencoded;charset=UTF-8", ...(options.headers || {}) },
  });
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    throw new Error(body.error || "通信に失敗しました");
  }
  return response.status === 204 ? null : response.json();
}

function showToast(message) {
  const toast = $("#toast");
  toast.textContent = message;
  toast.classList.add("show");
  clearTimeout(showToast.timer);
  showToast.timer = setTimeout(() => toast.classList.remove("show"), 2600);
}

function formatDate(iso, withTime = false) {
  if (!iso) return "未計測";
  return new Intl.DateTimeFormat("ja-JP", withTime
    ? { month: "numeric", day: "numeric", hour: "2-digit", minute: "2-digit" }
    : { month: "long", day: "numeric", weekday: "short" }).format(new Date(iso));
}

function relativeObserved(iso) {
  if (!iso) return "観測データなし";
  const hours = Math.max(0, Math.floor((Date.now() - new Date(iso).getTime()) / 3600000));
  if (hours === 0) return "この1時間以内に観測";
  if (hours < 24) return `${hours}時間前に観測`;
  return `${Math.floor(hours / 24)}日前に観測`;
}

function renderPlants() {
  const list = $("#plantList");
  list.replaceChildren();
  state.plants.forEach((plant) => {
    const button = document.createElement("button");
    button.className = `plant-item${plant.id === state.selectedId ? " active" : ""}`;
    button.type = "button";
    const avatar = document.createElement("span");
    avatar.className = "plant-avatar";
    avatar.textContent = plant.icon;
    const copy = document.createElement("span");
    const name = document.createElement("b");
    name.textContent = plant.name;
    const status = document.createElement("small");
    status.textContent = plant.status;
    copy.append(name, status);
    const value = document.createElement("span");
    value.className = "plant-value";
    value.textContent = plant.currentMoisture == null ? "--" : `${plant.currentMoisture}%`;
    button.append(avatar, copy, value);
    button.addEventListener("click", () => selectPlant(plant.id));
    list.append(button);
  });

  const latestDeleted = state.deleted[0];
  $("#undoButton").classList.toggle("hidden", !latestDeleted);
  $("#undoName").textContent = latestDeleted?.name || "";
  $("#dashboard").classList.toggle("hidden", state.plants.length === 0);
  $("#noPlants").classList.toggle("hidden", state.plants.length !== 0);
}

async function loadPlants(preferredId) {
  const data = await api("/api/plants");
  state.plants = data.plants;
  state.deleted = data.deleted;
  const candidate = preferredId ?? state.selectedId;
  state.selectedId = state.plants.some((plant) => plant.id === candidate)
    ? candidate
    : state.plants[0]?.id ?? null;
  if (state.selectedId) localStorage.setItem("mizumori-selected", state.selectedId);
  else localStorage.removeItem("mizumori-selected");
  renderPlants();
  if (state.selectedId) await loadReadings();
}

async function selectPlant(id) {
  if (id === state.selectedId) return;
  state.selectedId = id;
  localStorage.setItem("mizumori-selected", id);
  renderPlants();
  await loadReadings();
}

async function loadReadings() {
  state.readings = await api(`/api/plants/${state.selectedId}/readings`);
  renderDashboard();
}

function conditionCopy(value, threshold) {
  if (value == null) return ["未計測", "観測データがありません", "疑似データを挿入するか、現在の値を記録してください。"];
  if (value <= threshold) return ["水やりが必要", "土が乾いています", `設定した${threshold}%以下です。たっぷりと水を与えましょう。`];
  if (value <= threshold + 15) return ["もうすぐ水やり", "乾燥が進んでいます", "予測日を目安に、土の状態をこまめに確認しましょう。"];
  return ["水分は十分です", "快適な水分量です", "今は水やり不要です。根腐れを防ぐため、このまま観測します。"];
}

function renderDashboard() {
  const plant = state.plants.find((item) => item.id === state.selectedId);
  if (!plant || !state.readings) return;
  $("#plantName").textContent = plant.name;
  $("#plantMeta").textContent = `${plant.potLabel} · 水やりライン ${plant.wateringThreshold}%`;
  $("#lastObserved").textContent = relativeObserved(plant.lastRecordedAt);
  const current = state.readings.estimatedNow ?? plant.currentMoisture;
  const threshold = state.readings.threshold;
  const [badge, title, description] = conditionCopy(current, threshold);
  $("#conditionBadge").textContent = badge;
  $("#conditionTitle").textContent = title;
  $("#conditionText").textContent = description;
  $("#conditionCard").classList.toggle("needs-water", current != null && current <= threshold);
  $("#currentMoisture").textContent = current == null ? "--" : Math.round(current);
  $("#moistureGauge").style.setProperty("--value", current ?? 0);
  $("#readingCount").textContent = state.readings.actual.length;
  $("#storageMeter").style.width = `${state.readings.actual.length / 720 * 100}%`;
  $("#thresholdLegend").textContent = `水やりライン ${threshold}%`;
  const defaultDays = plant.potType === "LARGE" ? 19 : plant.potType === "SMALL" ? 10 : 14;
  const demoDays = state.demoDaysByPlant[plant.id] ?? defaultDays;
  state.demoDaysByPlant[plant.id] = demoDays;
  updateDemoSlope(demoDays, threshold);
  if (state.readings.nextWateringAt) {
    const watering = new Date(state.readings.nextWateringAt);
    const days = Math.max(0, Math.ceil((watering.getTime() - Date.now()) / 86400000));
    $("#nextWatering").textContent = current <= threshold ? "今日、水やりを" : formatDate(state.readings.nextWateringAt);
    $("#nextWateringSub").textContent = current <= threshold ? `${threshold}%以下になっています` : `あと約${days}日で${threshold}%に到達`;
  } else {
    $("#nextWatering").textContent = "予測待ち";
    $("#nextWateringSub").textContent = "観測後に表示されます";
  }
  const hasData = state.readings.actual.length > 0;
  $("#chart").classList.toggle("hidden", !hasData);
  $("#chartEmpty").classList.toggle("hidden", hasData);
  if (hasData) drawChart(state.readings.actual, state.readings.forecast, threshold);
}

function drawChart(actual, forecast, threshold) {
  const width = 1000, height = 310, left = 42, right = 18, top = 15, bottom = 32;
  const plotWidth = width - left - right, plotHeight = height - top - bottom;
  const nowTime = forecast.length
    ? new Date(forecast[0].recordedAt).getTime() - 3600000
    : new Date(actual[actual.length - 1].recordedAt).getTime();
  const minTime = nowTime - 720 * 3600000;
  const maxTime = nowTime + 360 * 3600000;
  const x = (iso) => left + (new Date(iso).getTime() - minTime) / (maxTime - minTime) * plotWidth;
  const y = (value) => top + (100 - value) / 100 * plotHeight;
  const makePath = (items) => items.map((item, index) => `${index ? "L" : "M"}${x(item.recordedAt).toFixed(2)},${y(item.moisture).toFixed(2)}`).join(" ");
  const actualPath = makePath(actual);
  const forecastWithOrigin = actual.length ? [actual[actual.length - 1], ...forecast] : forecast;
  const forecastPath = makePath(forecastWithOrigin);
  const actualArea = `${actualPath} L${x(actual[actual.length - 1].recordedAt)},${y(0)} L${x(actual[0].recordedAt)},${y(0)} Z`;
  const nowX = x(new Date(nowTime).toISOString());
  const grid = [0, 20, 40, 60, 80, 100].map((value) => `
    <line x1="${left}" y1="${y(value)}" x2="${width-right}" y2="${y(value)}" stroke="rgba(21,61,46,.08)" stroke-dasharray="3 5"/>
    <text x="${left-8}" y="${y(value)+3}" text-anchor="end">${value}</text>`).join("");
  const tickRatios = [0, .25, .5, .75, 1];
  const dateLabels = tickRatios.map((ratio, index) => {
    const time = minTime + ratio * (maxTime - minTime);
    const anchor = index === 0 ? "start" : index === tickRatios.length - 1 ? "end" : "middle";
    return `<text x="${x(new Date(time).toISOString())}" y="${height-5}" text-anchor="${anchor}">${formatDate(new Date(time).toISOString(), true)}</text>`;
  }).join("");
  $("#chart").innerHTML = `<svg viewBox="0 0 ${width} ${height}" preserveAspectRatio="none">
    <defs><linearGradient id="actualArea" x1="0" y1="0" x2="0" y2="1"><stop stop-color="#347b54" stop-opacity=".22"/><stop offset="1" stop-color="#347b54" stop-opacity="0"/></linearGradient></defs>
    ${grid}
    <line x1="${left}" y1="${y(threshold)}" x2="${width-right}" y2="${y(threshold)}" stroke="#b55845" stroke-width="1.4" stroke-dasharray="5 5"/>
    <path d="${actualArea}" fill="url(#actualArea)"/>
    <path d="${actualPath}" fill="none" stroke="#347b54" stroke-width="2.4" stroke-linejoin="round"/>
    <path d="${forecastPath}" fill="none" stroke="#d89055" stroke-width="2.2" stroke-dasharray="6 5" stroke-linejoin="round"/>
    <line x1="${nowX}" y1="${top}" x2="${nowX}" y2="${y(0)}" stroke="#153d2e" stroke-width="1" opacity=".35"/>
    <rect x="${nowX-18}" y="${top+2}" width="36" height="15" rx="7" fill="#153d2e"/><text x="${nowX}" y="${top+12}" fill="white" text-anchor="middle" style="fill:white;font-size:7px">NOW</text>
    ${dateLabels}
  </svg>`;
}

async function refreshAfterMutation(message) {
  await loadPlants(state.selectedId);
  showToast(message);
}

function selectedPlant() {
  return state.plants.find((plant) => plant.id === state.selectedId);
}

function updateDemoSlope(days, threshold = state.readings?.threshold ?? 20) {
  const numericDays = Number(days);
  $("#demoDaysInput").value = numericDays;
  $("#demoDaysOutput").value = numericDays;
  $("#demoRate").textContent = `−${((100 - threshold) / (numericDays * 24)).toFixed(3)}% / 時間`;
}

function openAddDialog() {
  $("#addError").textContent = "";
  $("#plantNameInput").value = "";
  $("#addDialog").showModal();
  setTimeout(() => $("#plantNameInput").focus(), 50);
}

$("#openAddButton").addEventListener("click", openAddDialog);
document.querySelectorAll("[data-open-add]").forEach((button) => button.addEventListener("click", openAddDialog));
$(".dialog-close").addEventListener("click", () => $("#addDialog").close());
$("#addPlantForm").addEventListener("submit", async (event) => {
  event.preventDefault();
  const name = $("#plantNameInput").value.trim();
  try {
    const plant = await api("/api/plants", { method: "POST", body: encodeForm({ name }) });
    $("#addDialog").close();
    await loadPlants(plant.id);
    showToast(`${plant.name}を追加しました`);
  } catch (error) { $("#addError").textContent = error.message; }
});

$("#settingsButton").addEventListener("click", () => {
  const plant = selectedPlant();
  if (!plant) return;
  $("#settingsPlantName").textContent = plant.name;
  $("#settingsNameInput").value = plant.name;
  $("#thresholdInput").value = plant.wateringThreshold;
  $("#thresholdOutput").value = plant.wateringThreshold;
  const potOption = document.querySelector(`input[name="potType"][value="${plant.potType}"]`);
  if (potOption) potOption.checked = true;
  const iconOption = document.querySelector(`input[name="plantIcon"][value="${plant.icon}"]`);
  if (iconOption) iconOption.checked = true;
  $("#settingsError").textContent = "";
  $("#settingsDialog").showModal();
});
$(".settings-close").addEventListener("click", () => $("#settingsDialog").close());
$("#thresholdInput").addEventListener("input", (event) => { $("#thresholdOutput").value = event.target.value; });
$("#settingsForm").addEventListener("submit", async (event) => {
  event.preventDefault();
  const plant = selectedPlant();
  const potType = document.querySelector('input[name="potType"]:checked')?.value;
  const icon = document.querySelector('input[name="plantIcon"]:checked')?.value;
  const name = $("#settingsNameInput").value.trim();
  const button = event.currentTarget.querySelector("button[type=submit]");
  button.disabled = true;
  try {
    await api(`/api/plants/${plant.id}/settings`, {
      method: "POST",
      body: encodeForm({ name, icon, threshold: $("#thresholdInput").value, potType }),
    });
    $("#settingsDialog").close();
    await refreshAfterMutation("観測設定と予測を更新しました");
  } catch (error) { $("#settingsError").textContent = error.message; }
  finally { button.disabled = false; }
});

$("#deleteButton").addEventListener("click", async () => {
  const plant = selectedPlant();
  if (!plant || !confirm(`${plant.name}と観測履歴を一覧から削除しますか？\n削除後も「元に戻す」で復元できます。`)) return;
  try {
    await api(`/api/plants/${plant.id}`, { method: "DELETE" });
    await loadPlants();
    showToast(`${plant.name}を削除しました`);
  } catch (error) { showToast(error.message); }
});

$("#undoButton").addEventListener("click", async () => {
  const plant = state.deleted[0];
  if (!plant) return;
  try {
    await api(`/api/plants/${plant.id}/restore`, { method: "POST" });
    await loadPlants(plant.id);
    showToast(`${plant.name}を元に戻しました`);
  } catch (error) { showToast(error.message); }
});

$("#waterButton").addEventListener("click", async (event) => {
  const plant = selectedPlant();
  if (!plant) return;
  event.currentTarget.disabled = true;
  try {
    await api(`/api/plants/${plant.id}/water`, { method: "POST" });
    await refreshAfterMutation("水やりを100%で記録しました");
  } catch (error) { showToast(error.message); }
  finally { event.currentTarget.disabled = false; }
});

$("#moistureInput").addEventListener("input", (event) => { $("#moistureOutput").value = event.target.value; });
$("#demoDaysInput").addEventListener("input", (event) => {
  const plant = selectedPlant();
  if (!plant) return;
  state.demoDaysByPlant[plant.id] = Number(event.target.value);
  updateDemoSlope(event.target.value);
});
$("#sensorForm").addEventListener("submit", async (event) => {
  event.preventDefault();
  const plant = selectedPlant();
  const button = event.currentTarget.querySelector("button");
  button.disabled = true;
  try {
    await api(`/api/plants/${plant.id}/reading`, { method: "POST", body: encodeForm({ moisture: $("#moistureInput").value }) });
    await refreshAfterMutation("センサー値を記録しました");
  } catch (error) { showToast(error.message); }
  finally { button.disabled = false; }
});

$("#demoButton").addEventListener("click", async (event) => {
  const plant = selectedPlant();
  if (!plant) return;
  if (plant.readingCount > 0 && !confirm(`${plant.name}の現在の履歴を、720件の疑似データで置き換えますか？`)) return;
  event.currentTarget.disabled = true;
  try {
    const dryingDays = state.demoDaysByPlant[plant.id] ?? 14;
    await api(`/api/plants/${plant.id}/demo`, { method: "POST", body: encodeForm({ dryingDays }) });
    await refreshAfterMutation(`${dryingDays}日設定で疑似データを生成しました`);
  } catch (error) { showToast(error.message); }
  finally { event.currentTarget.disabled = false; }
});

loadPlants().catch((error) => showToast(error.message));
