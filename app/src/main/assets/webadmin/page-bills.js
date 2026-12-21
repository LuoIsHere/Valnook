// Bills, read-only: they are recorded and changed on the phone. Totals and per-day sums come counted from the phone.
import { api, state, t, tn } from "./core.js";
import { el, sym, money, fmt, btn, iconBtn, menu, select, seg, $, when, dayLabel, qtyText, digitsOf,
  zoneYearMonth, zoneDayIso, addCivilMonths, formatCivilDate } from "./ui.js";
import { go } from "./router.js";
import { pageHead, detailPanel, split, emptyState, rowKeys, kv } from "./layout.js";

const B = () => state.session?.baseCurrency;

/* ---------- Shared with the statistics page ---------- */
export const category = id => state.billCategories?.find(c => c.id === id);
export const categoryName = c => (!c ? "" : c.customName || (state.locale.startsWith("zh") ? c.nameZh : c.nameEn) || c.nameZh || "");
export function catTitle(b) {
  const top = categoryName(category(b.categoryId)), sub = categoryName(category(b.subCategoryId));
  return top && sub ? `${top}-${sub}` : sub || top || "";
}
/** Every tag, hidden ones included; a bill's tags in the app's order. A tag deleted since the page loaded is left out. */
export const billTag = id => state.billTags?.find(x => x.id === id);
export const tagsOf = ids => (ids || []).map(billTag).filter(Boolean).sort((a, b) => a.sortOrder - b.sortOrder || a.id - b.id);
/** "#name" in the tag's colour, as the app's tag pill; a button when it does something. */
export const tagPill = (tag, attrs = {}) => el(attrs.onclick ? "button" : "span",
  { class: `btag c-${tag.color || "grey"}`, ...(attrs.onclick ? { type: "button" } : {}), ...attrs }, `#${tag.name}`);
const tagNames = list => list.map(x => x.name).join(state.locale.startsWith("zh") ? "、" : ", ");
export function catIcon(icon, color, size = "") {
  return el("span", { class: `cat-icon c-${color || "grey"} ${size}` }, sym(icon || "circle-question", size === "lg" ? "" : "sm"));
}
export const ymOf = ms => zoneYearMonth(ms);
export const ymNow = () => ymOf(Date.now());
export function addMonths(ym, n) { return addCivilMonths(ym, n); }
export function ymLabel(ym) { return formatCivilDate(`${ym}-01`, { year: "numeric", month: "long" }); }
/** ‹ November 2026 › : the label opens the months there are bills in; [range] is the first and last of them. */
export function monthSwitcher(ym, path, range) {
  const now = ymNow(), min = range?.first || ym, max = range?.last && range.last > now ? range.last : now;
  const months = []; for (let m = max; m >= min && months.length < 240; m = addMonths(m, -1)) months.push(m);
  const to = (m, motion) => go(path(m), { motion });
  const prev = iconBtn("chevron_left", t("previousMonth"), () => to(addMonths(ym, -1), "prev"));
  const next = iconBtn("chevron_right", t("nextMonth"), () => to(addMonths(ym, 1), "next"));
  prev.disabled = ym <= min; next.disabled = ym >= max;
  const label = el("button", { type: "button", class: "month-label", "aria-label": t("chooseMonth").replace("{month}", ymLabel(ym)),
    onclick: e => menu(e.currentTarget, months.map(m => ({ label: ymLabel(m), icon: m === ym ? "check" : null, run: () => m !== ym && to(m, m < ym ? "prev" : "next") }))) },
    el("span", { class: "num", text: ymLabel(ym) }), sym("chevron_down", "sm faint"));
  return el("div", { class: "month-switch", role: "group", "aria-label": t("month") }, prev, label, next);
}
/** A headline amount that rolls up when the page opens and moves from its last value when the month changes. */
export const keyed = (key, value, opts = {}) => money(value, B(), { count: true, key, ...opts });
export function compareTag(now, before, expense) {
  if (before == null) return null;
  const diff = Number(now) - Number(before);
  if (Math.abs(diff) < 0.005) return el("span", { class: "tag", text: t("sameAsLastMonth") });
  const pctPart = Number(before) > 0 ? `${state.locale.startsWith("zh") ? "（" : " ("}${new Intl.NumberFormat(state.locale, { maximumFractionDigits: 1, minimumFractionDigits: 1 }).format(Math.abs(diff) / Number(before) * 100)}%${state.locale.startsWith("zh") ? "）" : ")"}` : "";
  const good = expense ? diff < 0 : diff > 0;
  return el("span", { class: `tag ${good ? "pos" : "neg"}` }, el("span", { class: "mask", text: `${t(diff > 0 ? "moreThanLastMonth" : "lessThanLastMonth").replace("{amount}", fmt(Math.abs(diff).toFixed(2), B()))}${pctPart}` }));
}

/* ---------- Naming, as the app's bill list ---------- */
export const TYPE = () => ({ EXPENSE: t("expense"), INCOME: t("income"), TRANSFER: t("transfer"), REFUND: t("refund"), REIMBURSEMENT: t("reimbursement") });
const isSettlement = b => b.type === "REFUND" || b.type === "REIMBURSEMENT";
export function billTitle(b) {
  if (isSettlement(b)) return `${TYPE()[b.type]} · ${b.parentNote || catTitle(b) || t("deletedBill")}`;
  if (b.type === "TRANSFER") return b.note || t("transfer");
  return b.note || catTitle(b) || t("uncategorized");
}
export function billIcon(b) {
  if (b.type === "TRANSFER") return { icon: b.transferKind === "INTERNAL" ? "repeat" : "globe", color: "grey" };
  const c = category(b.subCategoryId) || category(b.categoryId);
  return { icon: c?.icon || "circle-question", color: category(b.categoryId)?.color || "grey" };
}
const outflow = b => b.type === "EXPENSE" || (b.type === "TRANSFER" && b.transferKind === "TO_EXTERNAL");
/** What a row shows: what moved in the account, in its currency; a transfer shows its sending side. */
function shown(b) {
  if (b.type === "TRANSFER") return b.transferKind === "FROM_EXTERNAL" ? { value: b.toAmount, currency: b.toCurrencyCode } : { value: b.accountAmount, currency: b.accountCurrencyCode };
  return b.cashAccountId || b.accountDeleted ? { value: b.accountAmount, currency: b.accountCurrencyCode } : { value: b.paid, currency: b.currencyCode };
}
function signed(b) {
  const s = shown(b), internal = b.type === "TRANSFER" && b.transferKind === "INTERNAL";
  return fmt(outflow(b) && !internal ? `-${s.value}` : s.value, s.currency, { sign: !internal && !outflow(b) });
}
function amountTone(b) {
  if ((b.type === "EXPENSE" || b.type === "INCOME") && !b.counted) return "faint";
  if (b.type === "TRANSFER" || isSettlement(b)) return "";
  return outflow(b) ? "loss" : "gain";
}
function tags(b) {
  return [(b.type === "EXPENSE" || b.type === "INCOME") && !b.counted ? [t("notCounted"), null] : null,
    Number(b.refunded) > 0 ? [t("refundedShort"), b.refunded] : null, Number(b.reimbursed) > 0 ? [t("reimbursedShort"), b.reimbursed] : null,
    b.reimburseState === "PENDING" || b.reimburseState === "PARTIAL" ? [t("pendingShort"), b.remaining] : null,
    b.reimburseState === "WAIVED" ? [t("waived"), null] : null, b.occurredAtMs > Date.now() ? [t("notYetPosted"), null] : null].filter(Boolean);
}
/** A label with its amount; only the amount blurs when amounts are hidden. */
const plain = (b, v) => fmt(v, undefined, { digits: digitsOf(b.currencyCode) });
const tagText = (b, [label, v]) => (v == null ? [label] : [`${label} `, el("span", { class: "mask", text: plain(b, v) })]);
const joined = (b, list) => list.flatMap((x, i) => (i ? [" · ", ...tagText(b, x)] : tagText(b, x)));
const subLabel = (accounts, id, deleted) => { const c = accounts.get(id); return c ? `${c.accountName} · ${c.name}` : deleted ? t("deletedAccount") : t("noAccount"); };
function where(b, accounts) {
  const side = (id, external) => (external ? b.counterparty || t("externalAccount") : accounts.get(id)?.accountName || t("deletedAccount"));
  if (b.type !== "TRANSFER") return b.cashAccountId ? accounts.get(b.cashAccountId)?.accountName || t("deletedAccount") : b.accountDeleted ? t("deletedAccount") : t("noAccount");
  return `${side(b.cashAccountId, b.transferKind === "FROM_EXTERNAL")} → ${side(b.toCashAccountId, b.transferKind === "TO_EXTERNAL")}`;
}

/* ---------- Page ---------- */
const PAGE = 80;
const active = () => { const f = state.bills; return !!(f.type || f.cat || f.sub || f.counted || f.tag || f.q); };
function query(ym) {
  const f = state.bills, p = new URLSearchParams({ month: ym });
  // A tag deleted or merged away on the phone leaves the filter, not an empty list nobody can clear.
  if (f.tag && f.tag !== "none" && !billTag(Number(f.tag))) f.tag = "";
  if (f.type) p.set("type", f.type); if (f.cat) p.set("categoryId", f.cat); if (f.sub) p.set("cashAccountId", f.sub);
  if (f.tag) p.set("tag", f.tag);
  if (f.counted) p.set("counted", f.counted); if (f.q.trim()) { p.set("query", f.q.trim()); if (f.scope === "all") p.set("scope", "all"); }
  return `/api/v1/bills?${p}`;
}

/** Routes: #/bills, #/bills/recurring, #/bills/recurring/<id>, #/bills/<month>, #/bills/<month>/<id>, and #/bills/<id>. */
export async function billsPage(r) {
  if (r.a === "recurring") return recurringPage(r.b ? Number(r.b) : null);
  let ym = /^\d{4}-\d{2}$/.test(r.a || "") ? r.a : state.bills.month || ymNow(), id = r.b ? Number(r.b) : null, detail = null;
  if (/^\d+$/.test(r.a || "") && !r.b) {
    id = Number(r.a);
    detail = await api(`/api/v1/bills/${id}`).catch(e => (e.code === "NOT_FOUND" ? null : Promise.reject(e)));
    if (detail) ym = ymOf(detail.bill.occurredAtMs);
  }
  state.bills.month = ym;
  const [data, open] = await Promise.all([api(query(ym)), id && !detail ? api(`/api/v1/bills/${id}`).catch(e => (e.code === "NOT_FOUND" ? null : Promise.reject(e))) : detail]);
  state.billsData = data;
  const accounts = new Map(data.cashAccounts.map(c => [c.id, c]));
  const head = pageHead(t("bills"), [`${ymLabel(ym)} · ${tn("billCount", data.monthCount)} · ${t("viewOnly")}`],
    [btn(t("recurringBills"), () => go("bills/recurring"), "tonal", "repeat"),
      monthSwitcher(ym, m => `bills/${m}`, { first: data.firstMonth, last: data.lastMonth })], "Bills");
  head.querySelector(".head-actions").classList.add("with-month");
  const main = el("div", {}, kpis(ym, data), el("div", { id: "bills-totals-notes" }, totalsNotes(data)),
    el("div", { class: "reveal spaced-l" }, filterBar(ym, data), el("div", { id: "bill-list", class: "slide" }, billList(ym, data, id, accounts))));
  return [head, el("div", { class: "page" }, split(main, open ? billDetail(open, accounts) : null))];
}

/**
 * The summary tiles: with a filter set, expense, income and balance count the bills it keeps (data.filtered). Transfers
 * are neither expense nor income, so with only transfers kept those three show a dash and no comparison.
 */
function kpis(ym, data) {
  const totals = data.totals, previous = data.previous, none = data.filtered && state.bills.type === "TRANSFER";
  const tileLink = (label, value, foot, href) => el("a", { class: "tile kpi kpi-link", href }, el("div", { class: "k" }, label, sym("chevron_right", "sm")),
    el("div", { class: "v" }, value), foot ? el("div", { class: "d" }, foot) : null);
  const amount = (key, value, opts) => (none ? el("span", { class: "num", text: "—" }) : keyed(key, value, opts));
  return el("div", { class: "kpis slide" },
    tileLink(t("expense"), amount("bills-expense", totals.expense), none ? null : compareTag(totals.expense, previous?.expense, true), `#/statistics/expense/${ym}`),
    tileLink(t("income"), amount("bills-income", totals.income), none ? null : compareTag(totals.income, previous?.income, false), `#/statistics/income/${ym}`),
    el("div", { class: "tile kpi" }, el("div", { class: "k", text: t("balanceShort") }), el("div", { class: "v" }, amount("bills-balance", totals.balance, { tone: true, sign: true })),
      !none && Number(data.savings) > 0 ? el("div", { class: "d faint" }, `${t("savedByDiscounts")} `, el("span", { class: "mask", text: fmt(data.savings, B()) })) : null),
    el("div", { class: "tile kpi" }, el("div", { class: "k", text: t("pendingReimbursement") }), el("div", { class: "v" }, keyed("bills-pending", data.pending.total)),
      el("div", { class: "d faint", text: data.pending.count ? tn("pendingCount", data.pending.count) : t("nonePending") })));
}

/** Under the tiles: how many bills a filtered total counts, and whether some currencies had no rate. */
const totalsNotes = data => [data.filtered ? el("p", { class: "filtered-note", text: tn("filteredCount", data.items.length) }) : null,
  data.totals.partial ? el("p", { class: "incomplete-note", text: t("ratesMissingLeftOut") }) : null].filter(Boolean);

async function redraw() {
  const ym = state.bills.month, id = Number(location.hash.split("/")[3]) || null;
  const data = await api(query(ym)); state.billsData = data;
  const accounts = new Map(data.cashAccounts.map(c => [c.id, c]));
  // The tiles stay and only their contents change, so their entrance animation does not run again.
  const tiles = $(".kpis"), next = kpis(ym, data);
  if (tiles) [...tiles.children].forEach((tile, i) => {
    const fresh = next.children[i]; if (!fresh) return;
    tile.replaceChildren(...fresh.childNodes); if (fresh.hasAttribute("href")) tile.setAttribute("href", fresh.getAttribute("href"));
  });
  $("#bills-totals-notes")?.replaceChildren(...totalsNotes(data));
  $("#bill-list")?.replaceChildren(billList(ym, data, id, accounts));
  const bar = $(".filters"), focused = document.activeElement, label = focused?.getAttribute("aria-label");
  if (bar) { const next = filterBar(ym, data); bar.replaceWith(next); if (bar.contains(focused) && label) $(`[aria-label="${label}"]`, next)?.focus(); }
}

function filterBar(ym, data) {
  const f = state.bills;
  const set = patch => { Object.assign(f, patch, { shown: PAGE, day: "" }); redraw(); };
  // As in the app, type and category never contradict each other: a category sets the type to its kind (category
  // kinds and bill types share the names EXPENSE and INCOME), and a type the category cannot match drops it. A
  // transfer has no category at all.
  const kindOf = id => category(Number(id))?.kind;
  const conflicts = v => { const kind = f.cat ? kindOf(f.cat) : null; return v === "TRANSFER" || (!!v && !!kind && kind !== v); };
  const chip = (v, text) => el("button", { type: "button", class: "chip", "aria-pressed": String(f.type === v),
    onclick: () => set({ type: v, cat: conflicts(v) ? "" : f.cat }) }, text);
  // Expense or income lists only its own kind of categories; any type lists both, each named with its kind.
  const kinds = f.type === "EXPENSE" || f.type === "INCOME" ? [f.type] : ["EXPENSE", "INCOME"];
  const catOpts = [{ value: "", label: t("allCategories") }];
  // A hidden category stays listed while it is the one picked, with its parent, so the select can still show it.
  const picked = (state.billCategories || []).find(x => String(x.id) === String(f.cat));
  const listed = x => !x.hidden || x === picked || x.id === picked?.parentId;
  for (const kind of kinds) for (const c of (state.billCategories || []).filter(x => x.kind === kind && !x.parentId && listed(x))) {
    catOpts.push({ value: c.id, label: kinds.length > 1 ? `${kind === "EXPENSE" ? t("expense") : t("income")} · ${categoryName(c)}` : categoryName(c) });
    for (const s of state.billCategories.filter(x => x.parentId === c.id && listed(x))) catOpts.push({ value: s.id, label: `　${categoryName(s)}` });
  }
  const cat = select("cat", catOpts, f.cat); cat.setAttribute("aria-label", t("filterCategory")); cat.disabled = f.type === "TRANSFER";
  cat.addEventListener("change", () => set(cat.value ? { cat: cat.value, type: kindOf(cat.value) || f.type } : { cat: "" }));
  const acc = select("sub", [{ value: "", label: t("allAccounts") }, ...data.cashAccounts.map(c => ({ value: c.id, label: `${c.accountName} · ${c.name}` }))], f.sub);
  acc.setAttribute("aria-label", t("filterAccount")); acc.addEventListener("change", () => set({ sub: acc.value }));
  const counted = select("counted", [{ value: "", label: t("countedAll") }, { value: "true", label: t("countedYes") }, { value: "false", label: t("countedNo") }], f.counted);
  counted.setAttribute("aria-label", t("filterCounted")); counted.addEventListener("change", () => set({ counted: counted.value }));
  // Hidden tags are offered too: their bills keep them.
  const tagList = tagsOf((state.billTags || []).map(x => x.id));
  const tag = tagList.length || f.tag ? select("tag", [{ value: "", label: t("allTags") }, { value: "none", label: t("untagged") },
    ...tagList.map(x => ({ value: x.id, label: `#${x.name}` }))], f.tag) : null;
  if (tag) { tag.setAttribute("aria-label", t("filterTag")); tag.addEventListener("change", () => set({ tag: tag.value })); }
  const scope = seg([{ value: "month", label: t("thisMonthShort") }, { value: "all", label: t("allMonths") }], f.scope, v => set({ scope: v }), "sm");
  scope.setAttribute("aria-label", t("searchScope")); scope.hidden = !f.q.trim();
  let timer;
  const search = el("label", { class: "search" }, sym("search", "sm"),
    el("input", { type: "search", placeholder: t("searchNotes"), value: f.q, "aria-label": t("searchNotes"),
      oninput: e => { f.q = e.target.value; scope.hidden = !f.q.trim(); clear.hidden = !active(); clearTimeout(timer); timer = setTimeout(redraw, 250); } }));
  const clear = btn(t("clearFilters"), () => set({ type: "", cat: "", sub: "", counted: "", tag: "", q: "", scope: "month" }), "ghost sm", "filter_x");
  clear.hidden = !active();
  return el("div", { class: "filters", role: "search" },
    chip("", t("all")), chip("EXPENSE", t("expense")), chip("INCOME", t("income")), chip("TRANSFER", t("transfer")), el("span", { class: "gap6" }),
    el("label", { class: "chip field-chip" }, sym("shapes", "sm"), cat), el("label", { class: "chip field-chip" }, sym("accounts", "sm"), acc),
    el("label", { class: "chip field-chip" }, counted), tag ? el("label", { class: "chip field-chip" }, tag) : null, clear, el("span", { class: "grow" }), scope, search);
}

function billList(ym, data, selected, accounts) {
  const f = state.bills, items = data.items;
  const list = el("div", { class: "list", role: "listbox", "aria-label": t("bills") });
  if (!items.length) {
    list.append(emptyState(f.q ? "search" : "bills", f.q ? t("noNoteMatch") : active() ? t("noBillMatch") : t("noBillsThisMonth")));
    return el("div", {}, list);
  }
  if (f.day) {
    // A day opened from the statistics page may lie past the first page: show down to it.
    const at = items.findIndex(b => zoneDayIso(b.occurredAtMs) === f.day);
    if (at >= 0) f.shown = Math.max(f.shown, at + PAGE / 2);
  }
  const days = new Map(data.days.map(d => [d.date, d.totals]));
  let shownCount = 0, day = "";
  for (const b of items) {
    if (shownCount >= f.shown) break;
    const iso = zoneDayIso(b.occurredAtMs);
    if (iso !== day) {
      day = iso; const tot = days.get(iso);
      list.append(el("div", { class: `day-head ${f.day === iso ? "flash" : ""}`, id: `day-${iso}` }, el("span", { text: dayLabel(b.occurredAtMs) }),
        el("span", { class: "day-tot" }, tot && Number(tot.expense) > 0 ? el("span", {}, `${t("expense")} `, el("span", { class: "mask loss", text: fmt(tot.expense, B()) })) : null,
          tot && Number(tot.income) > 0 ? el("span", {}, `${t("income")} `, el("span", { class: "mask gain", text: fmt(tot.income, B()) })) : null)));
    }
    list.append(billRow(b, selected, ym, accounts)); shownCount++;
  }
  const count = el("p", { class: "faint small centered", text: active() ? tn(f.q && f.scope === "all" ? "foundAllMonths" : "foundCount", items.length) : tn("billCount", items.length) });
  const out = el("div", {}, list, count);
  if (items.length > shownCount) {
    const more = el("div", { class: "load-more" }, btn(t("loadMoreLeft").replace("{n}", items.length - shownCount), () => { f.shown += PAGE; redraw(); }, "tonal"));
    out.insertBefore(more, count);
    const io = new IntersectionObserver(es => { if (es.some(e => e.isIntersecting)) { io.disconnect(); f.shown += PAGE; redraw(); } }, { rootMargin: "200px" });
    requestAnimationFrame(() => io.observe(more));
  }
  if (f.day) requestAnimationFrame(() => { $(`#day-${f.day}`)?.scrollIntoView({ block: "center", behavior: "smooth" }); f.day = ""; });
  return out;
}
function billRow(b, selected, ym, accounts) {
  const ic = billIcon(b), tg = tags(b);
  const spent = b.type === "EXPENSE" && Number(b.refunded) + Number(b.reimbursed) > 0 && Number(b.remaining) <= 0;
  const details = [b.note && b.type !== "TRANSFER" && !isSettlement(b) ? catTitle(b) : null, where(b, accounts), when(b.occurredAtMs, "time")].filter(Boolean);
  const month = ymOf(b.occurredAtMs);
  return rowKeys(el("div", { class: `row cols-records ${spent ? "spent" : ""}`, role: "option", "data-key": String(b.id), "aria-selected": String(b.id === selected) },
    catIcon(ic.icon, ic.color),
    el("div", { class: "min0" }, el("div", { class: "rec-title" }, el("strong", { text: billTitle(b) }),
      b.recurringId != null ? el("span", { class: "clip", title: b.recurringName || t("recurringBill") }, sym("repeat", "sm")) : null, rowTags(b),
      b.imageCount ? el("span", { class: "clip", title: tn("imageCount", b.imageCount) }, sym("paperclip", "sm"), String(b.imageCount)) : null),
      el("div", { class: "rec-sub", text: details.join(" · ") })),
    el("div", { class: "rec-amt" }, el("strong", { class: `mask ${amountTone(b)}`, text: signed(b) }),
      Number(b.discount) > 0 ? el("div", { class: "sub gain" }, `${t("discountShort")} `, el("span", { class: "mask", text: plain(b, b.discount) })) : null,
      tg.length ? el("div", { class: "sub" }, joined(b, tg)) : null)),
  () => go(selected === b.id ? `bills/${ym}` : `bills/${month}/${b.id}`));
}

/** Beside the title, as in the app's row: the first two tags and how many more; hovering names them all. */
function rowTags(b) {
  const list = tagsOf(b.tagIds);
  if (!list.length) return null;
  return el("span", { class: "btags", title: tagNames(list) }, list.slice(0, 2).map(x => tagPill(x)),
    list.length > 2 ? el("span", { class: "btag-more", text: `+${list.length - 2}` }) : null);
}

/* ---------- Detail ---------- */
function billDetail(data, accounts) {
  const b = data.bill, ic = billIcon(b), ym = ymOf(b.occurredAtMs), tg = tags(b);
  const link = (id, deleted) => (accounts.get(id) ? el("a", { href: `#/accounts/${accounts.get(id).accountId}`, class: "link-btn", text: subLabel(accounts, id) }) : subLabel(accounts, id, deleted));
  const rows = [[t("time"), when(b.occurredAtMs)]];
  if (b.recurringId != null) {
    const idx = b.recurringIndex != null ? b.recurringIndex + 1 : null;
    const src = idx != null && b.recurringName
      ? t("recurringSource").replace("{name}", b.recurringName).replace("{n}", idx)
      : b.recurringName || t("recurringBill");
    rows.push([t("recurringBill"), el("a", { href: `#/bills/recurring/${b.recurringId}`, class: "link-btn", text: src })]);
  }
  if (b.type === "TRANSFER") {
    rows.push([t("transferOut"), b.transferKind === "FROM_EXTERNAL" ? `${t("externalAccount")} · ${b.counterparty || t("notFilled")}` : link(b.cashAccountId, b.accountDeleted)]);
    rows.push([t("transferIn"), b.transferKind === "TO_EXTERNAL" ? `${t("externalAccount")} · ${b.counterparty || t("notFilled")}` : link(b.toCashAccountId, false)]);
    if (b.transferKind === "INTERNAL" && b.toCurrencyCode && b.toCurrencyCode !== b.accountCurrencyCode)
      rows.push([t("amountOut"), money(b.accountAmount, b.accountCurrencyCode)], [t("amountIn"), money(b.toAmount, b.toCurrencyCode)]);
    if (Number(b.fee)) rows.push([t("fee"), money(b.fee, b.accountCurrencyCode)]);
  } else {
    rows.push([isSettlement(b) ? t("receivedIn") : t("account"), b.cashAccountId || b.accountDeleted ? link(b.cashAccountId, b.accountDeleted) : t("noAccount")]);
    rows.push([t("category"), catTitle(b) || t("uncategorized")]);
    if (Number(b.discount) > 0) rows.push([t("originalAmount"), money(b.amount, b.currencyCode)], [t("discount"), el("span", { class: "gain" }, money(b.discount, b.currencyCode))], [t("paid"), money(b.paid, b.currencyCode)]);
    else if (b.currencyCode !== b.accountCurrencyCode) rows.push([t("amount"), money(b.paid, b.currencyCode)]);
    if (b.currencyCode !== b.accountCurrencyCode) {
      const src = { AUTO: t("rateAuto"), MANUAL: t("rateManual"), ONE_TIME: t("rateOneTime"), DERIVED: t("rateDerived") }[b.rateSource] || "";
      rows.push([t("rate"), `1 ${b.currencyCode} = ${qtyText(b.rate)} ${b.accountCurrencyCode}${src ? ` · ${src}` : ""}`], [t("accountAmount"), money(b.accountAmount, b.accountCurrencyCode)]);
    }
    if (b.type === "EXPENSE" || b.type === "INCOME") rows.push([t("countedInStats"), b.counted ? (b.reimburseState === "WAIVED" ? t("countedWaived") : t("countedYesShort")) : t("countedNoShort")]);
    if (b.reimbursable) rows.push([t("reimbursementLabel"), el("span", {}, t(`reimburse_${b.reimburseState}`),
      b.reimburseState === "PENDING" || b.reimburseState === "PARTIAL" ? [` · ${t("leftToReceive")} `, money(b.remaining, b.currencyCode)] : null)], [t("payer"), b.counterparty || t("notFilled")]);
  }
  // A tag lists the month's bills with it, as the filter does.
  const billTags = tagsOf(b.tagIds);
  if (billTags.length) rows.push([t("tags"), el("span", { class: "tag-row" }, billTags.map(x => tagPill(x, { title: t("filterByTag").replace("{name}", x.name),
    onclick: () => { Object.assign(state.bills, { tag: String(x.id), shown: PAGE, day: "" }); go(`bills/${state.bills.month}`); } })))]);
  if (b.imageCount) rows.push([t("images"), tn("imagesOnPhone", b.imageCount)]);
  if (b.note && billTitle(b) !== b.note) rows.push([t("note"), b.note, true]);
  const mini = (x, title) => { const i = billIcon(x), m = ymOf(x.occurredAtMs);
    return el("div", { class: "mini-row", tabindex: "0", role: "link", onclick: () => go(`bills/${m}/${x.id}`), onkeydown: e => { if (e.key === "Enter") go(`bills/${m}/${x.id}`); } },
      catIcon(i.icon, i.color, "sm"), el("div", { class: "grow" }, el("strong", { text: title }), el("div", { class: "sub", text: `${when(x.occurredAtMs)} · ${where(x, accounts)}` })),
      el("strong", { class: `mask ${amountTone(x)}`, text: signed(x) })); };
  const sections = [];
  if (data.children.length) sections.push(el("div", { class: "section" }, el("div", { class: "section-head" }, el("h2", { text: t("refundsAndReimbursements") }),
    el("span", { class: "faint small" }, Number(b.remaining) > 0 ? [`${t("netAmount")} `, money(b.remaining, b.currencyCode)] : t("allReturned"))),
    el("div", {}, data.children.map(k => mini(k, `${TYPE()[k.type]}${k.note ? ` · ${k.note}` : ""}`)))));
  if (isSettlement(b) && data.parent) sections.push(el("div", { class: "section" }, el("div", { class: "section-head" }, el("h2", { text: t("originalBill") })), mini(data.parent, billTitle(data.parent))));
  const actions = b.type === "EXPENSE" || b.type === "INCOME" ? [btn(t("viewCategoryStats"), () => { state.statsOpen = new Set([b.categoryId]); go(`statistics/${b.type === "EXPENSE" ? "expense" : "income"}/${ym}`); }, "tonal", "statistics")] : [];
  return detailPanel({ back: `bills/${state.bills.month}`, avatar: catIcon(ic.icon, ic.color, "lg"), title: billTitle(b),
    sub: isSettlement(b) ? catTitle(b) : [TYPE()[b.type], b.type === "TRANSFER" ? t(b.transferKind === "INTERNAL" ? "betweenAccounts" : "externalAccount") : null].filter(Boolean).join(" · "),
    total: el("div", {}, el("div", { class: `big mask ${amountTone(b)}`, text: signed(b) }), tg.length ? el("div", { class: "tag-row" }, tg.map(x => el("span", { class: "tag" }, tagText(b, x)))) : null),
    body: el("div", {}, kv(rows), ...sections, actions.length ? el("div", { class: "actions-row" }, actions) : null,
      el("p", { class: "phone-note" }, sym("phone", "sm"), t("billOnPhone"))) });
}

/* ---------- Recurring bills (read-only) ---------- */
function repeatText(rule) {
  const zh = state.locale.startsWith("zh");
  const weekday = formatCivilDate(rule.anchorDate, { weekday: zh ? "short" : "long" });
  const monthLabel = formatCivilDate(rule.anchorDate, { month: "long" });
  const monthDay = formatCivilDate(rule.anchorDate, { month: "short", day: "numeric" });
  if (rule.unit === "DAY") return rule.every === 1 ? t("recurringDaily") : tn("recurringEveryDays", rule.every);
  if (rule.unit === "WEEK") return (rule.every === 1 ? t("recurringWeekly") : tn("recurringEveryWeeks", rule.every)).replace("{day}", weekday);
  if (rule.unit === "MONTH") {
    if (rule.monthEnd) return rule.every === 1 ? t("recurringMonthlyLast") : tn("recurringEveryMonthsLast", rule.every);
    return (rule.every === 1 ? t("recurringMonthlyDay") : tn("recurringEveryMonthsDay", rule.every)).replace("{d}", rule.dayOfMonth);
  }
  if (rule.monthEnd) return (rule.every === 1 ? t("recurringYearlyLast") : tn("recurringEveryYearsLast", rule.every)).replace("{m}", monthLabel);
  return (rule.every === 1 ? t("recurringYearlyDay") : tn("recurringEveryYearsDay", rule.every)).replace("{md}", monthDay);
}
function repeatEndText(rule) {
  if (rule.endDate) return t("recurringEndDate").replace("{date}", rule.endDate);
  if (rule.endCount != null) return tn("recurringEndCount", rule.endCount);
  return t("recurringEndNever");
}
function pauseReasonText(item) {
  if (item.state === "ENDED") return t("recurringEnded");
  if (item.state === "PAUSED") {
    return ({ ACCOUNT_DELETED: t("recurringPauseAccount"), CATEGORY_DELETED: t("recurringPauseCategory"), FAILED: t("recurringPauseFailed") })[item.pauseReason] || t("recurringPauseUser");
  }
  if (item.waitingCount > 0) return tn("recurringWaitingRate", item.waitingCount);
  return "";
}
async function recurringPage(selectedId) {
  const data = await api("/api/v1/recurring-bills");
  const accounts = new Map(data.cashAccounts.map(c => [c.id, c]));
  const selected = selectedId ? data.items.find(x => x.id === selectedId) : null;
  const head = pageHead(t("recurringBills"), [t("viewOnly")], [btn(t("recurringBackToBills"), () => go(`bills/${state.bills.month || ymNow()}`), "ghost", "chevron_left")], "Recurring bills");
  const summary = el("div", { class: "kpis slide" },
    el("div", { class: "tile kpi" }, el("div", { class: "k", text: `${t("recurringPerMonth")} · ${t("expense")}` }),
      el("div", { class: "v" }, money(data.monthly.expense, data.baseCurrency || undefined))),
    el("div", { class: "tile kpi" }, el("div", { class: "k", text: `${t("recurringPerMonth")} · ${t("income")}` }),
      el("div", { class: "v" }, money(data.monthly.income, data.baseCurrency || undefined))));
  const notes = [el("p", { class: "faint small", text: t("recurringPerMonthHint") }),
    data.monthly.partial ? el("p", { class: "incomplete-note", text: t("ratesMissingLeftOut") }) : null].filter(Boolean);
  const groups = [["ACTIVE", t("recurringActive")], ["PAUSED", t("recurringPaused")], ["ENDED", t("recurringEnded")]];
  const list = el("div", { class: "list", role: "listbox", "aria-label": t("recurringBills") });
  if (!data.items.length) list.append(emptyState("repeat", t("recurringEmpty")));
  for (const [st, label] of groups) {
    const items = data.items.filter(x => x.state === st);
    if (!items.length) continue;
    list.append(el("div", { class: "day-head" }, el("span", { text: label }), el("span", { class: "faint small", text: String(items.length) })));
    for (const item of items) {
      const cat = category(item.subCategoryId) || category(item.categoryId);
      const ic = item.type === "TRANSFER" ? { icon: "repeat", color: "grey" } : { icon: cat?.icon || "circle-question", color: category(item.categoryId)?.color || "grey" };
      const reason = pauseReasonText(item);
      const rightSub = reason || (item.nextDueDate ? t("recurringNext").replace("{date}", item.nextDueDate) : "");
      list.append(rowKeys(el("div", { class: "row cols-records", role: "option", "data-key": String(item.id), "aria-selected": String(item.id === selectedId) },
        catIcon(ic.icon, ic.color),
        el("div", { class: "min0" }, el("div", { class: "rec-title" }, el("strong", { text: item.name }),
          el("span", { class: "faint small", text: repeatText(item.rule) })),
        el("div", { class: "rec-sub", text: [where(item, accounts), rightSub].filter(Boolean).join(" · ") })),
        el("div", { class: "rec-amt" }, el("strong", { class: `mask ${item.type === "INCOME" ? "gain" : item.type === "EXPENSE" ? "loss" : ""}`, text: fmt(item.type === "EXPENSE" ? `-${item.amount}` : item.amount, item.currencyCode, { sign: item.type === "INCOME" }) }))),
      () => go(item.id === selectedId ? "bills/recurring" : `bills/recurring/${item.id}`)));
    }
  }
  const detail = selected ? recurringDetail(selected, accounts) : null;
  const main = el("div", {}, summary, ...notes, el("div", { class: "reveal spaced-l" }, list));
  return [head, el("div", { class: "page" }, split(main, detail))];
}
function recurringDetail(item, accounts) {
  const cat = category(item.subCategoryId) || category(item.categoryId);
  const ic = item.type === "TRANSFER" ? { icon: "repeat", color: "grey" } : { icon: cat?.icon || "circle-question", color: category(item.categoryId)?.color || "grey" };
  const reason = pauseReasonText(item);
  const rows = [
    [t("recurringRepeat"), repeatText(item.rule)],
    [t("recurringEnd"), repeatEndText(item.rule)],
    [t("recurringFirstDate"), item.rule.anchorDate],
    [t("recurringTime"), item.rule.time],
    [t("status"), reason || t("recurringActive")],
    [t("account"), where(item, accounts)],
  ];
  if (item.nextDueDate && item.state === "ACTIVE") rows.push([t("recurringNext").replace(" {date}", ""), item.nextDueDate]);
  if (item.type !== "TRANSFER") rows.push([t("category"), catTitle(item) || t("uncategorized")]);
  rows.push([t("recurringRecorded").replace(" {n}", ""), String(item.recordedCount)]);
  const itemTags = tagsOf(item.tagIds);
  if (itemTags.length) rows.push([t("tags"), el("span", { class: "tag-row" }, itemTags.map(x => tagPill(x)))]);
  if (item.note) rows.push([t("note"), item.note, true]);
  return detailPanel({ back: "bills/recurring", avatar: catIcon(ic.icon, ic.color, "lg"), title: item.name,
    sub: TYPE()[item.type] || item.type,
    total: el("div", { class: `big mask ${item.type === "INCOME" ? "gain" : item.type === "EXPENSE" ? "loss" : ""}`, text: fmt(item.type === "EXPENSE" ? `-${item.amount}` : item.amount, item.currencyCode, { sign: item.type === "INCOME" }) }),
    body: el("div", {}, kv(rows), el("p", { class: "phone-note" }, sym("phone", "sm"), t("recurringOnPhone"))) });
}
