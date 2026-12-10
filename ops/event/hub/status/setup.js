// Runs inside hub-status (node + socket.io-client from Uptime Kuma itself), from hub.sh configure:
// creates the hub-admin account on first run, one monitor per service and the public status page.
// The password comes in KUMA_PASSWORD; nothing is printed but counts.
const { io } = require("/app/node_modules/socket.io-client");

const password = process.env.KUMA_PASSWORD;
const domain = process.env.HUB_DOMAIN;
if (!password || !domain) {
    console.error("status: KUMA_PASSWORD and HUB_DOMAIN are required");
    process.exit(1);
}

// Checked from inside the compose network, so a broken proxy or certificate shows up on its own row
const services = [
    ["Amaterasu", "http://amaterasu-web/"],
    ["Home", "http://hub-home/"],
    ["Cheat sheets", "http://hub-wiki/login"],
    ["Files", "http://hub-files/status.php"],
    ["Chat", "http://hub-chat:3000/api/info"],
    ["Pad", "http://hub-pad:3000/status"],
    ["CyberChef", "http://hub-cyberchef:8000/"],
    ["IT-Tools", "http://hub-tools/"],
    ["DevDocs", "http://hub-devdocs:9292/"],
    ["GTFOBins", "http://hub-gtfobins/"],
    ["LOLBAS", "http://hub-lolbas/"],
    ["Draw", "http://hub-draw:8080/"],
    ["Paste", "http://hub-paste:8080/"],
];

const socket = io("http://localhost:3001", { transports: ["websocket"], reconnection: false });
// The server registers its handlers after it sends "info"; anything sent earlier is dropped
const ready = new Promise((resolve) => socket.once("info", resolve));
const call = (event, ...args) => new Promise((resolve, reject) => {
    const t = setTimeout(() => reject(new Error(`${event} timed out`)), 30000);
    socket.emit(event, ...args, (res) => { clearTimeout(t); resolve(res); });
});
const ok = (res, what) => {
    if (res && res.ok === false) throw new Error(`${what}: ${res.msg}`);
    return res;
};

let monitors = null;
let pages = null;
socket.on("monitorList", (list) => { monitors = list; });
socket.on("statusPageList", (list) => { pages = list; });

async function main() {
    await new Promise((resolve, reject) => {
        socket.on("connect", resolve);
        socket.on("connect_error", reject);
    });
    await ready;
    await new Promise((r) => setTimeout(r, 500));
    if (await call("needSetup")) {
        ok(await call("setup", "hub-admin", password), "setup");
        console.log("status: admin account created");
    }
    ok(await call("login", { username: "hub-admin", password, token: "" }), "login");
    for (let i = 0; i < 50 && (monitors === null || pages === null); i++) await new Promise((r) => setTimeout(r, 200));
    const byName = new Map(Object.values(monitors || {}).map((m) => [m.name, m]));
    let added = 0;
    for (const [name, url] of services) {
        if (byName.has(name)) continue;
        const res = ok(await call("add", {
            type: "http", name, url, method: "GET", interval: 60, retryInterval: 30, resendInterval: 0,
            maxretries: 2, timeout: 20, accepted_statuscodes: ["200-399"], maxredirects: 10,
            notificationIDList: {}, ignoreTls: false, upsideDown: false, expiryNotification: false,
            active: true, conditions: [], kafkaProducerSaslOptions: { mechanism: "None" },
            kafkaProducerBrokers: [],
        }), `add ${name}`);
        byName.set(name, { id: res.monitorID, name });
        added++;
    }
    const slug = "event";
    if (!Object.values(pages || {}).some((p) => p.slug === slug)) {
        ok(await call("addStatusPage", "Event services", slug), "addStatusPage");
    }
    const list = services.map(([name]) => ({ id: byName.get(name).id }));
    ok(await call("saveStatusPage", slug, {
        slug, title: "Event services", description: "Is it down, or is it me?",
        theme: "auto", published: true, showTags: false, domainNameList: [], customCSS: "",
        footerText: null, showPoweredBy: false, autoRefreshInterval: 60, rssTitle: null,
        showOnlyLastHeartbeat: false, showCertificateExpiry: false,
        analyticsType: null, analyticsId: null, analyticsScriptUrl: null,
    }, "/icon.svg", [{ name: "Services", monitorList: list }]), "saveStatusPage");
    // The status page, not the sign-in form, at /
    ok(await call("setSettings", { entryPage: `statusPage-${slug}` }, password), "setSettings");
    console.log(`status: ${services.length} monitors (${added} new), page /status/${slug}`);
}

main().then(() => { socket.close(); process.exit(0); }, (e) => {
    console.error(`status: ${e.message}`);
    socket.close();
    process.exit(1);
});
