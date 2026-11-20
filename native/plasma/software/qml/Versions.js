// Version order for Agora, so an app only shows Update when the catalog's
// version is newer than the installed one. A plain "!==" offered a downgrade
// whenever someone had a newer build than the store (an .adpk from a file,
// or a store that hadn't been republished yet).
//
// The rules, for the versions DeskDroid's packages actually use:
// - Numbers compare as numbers: 0.1.11 > 0.1.7, 26.8.2.2 > 26.8.2.
// - A number after a dash is a package revision: 160.0-2 > 160.0.
// - Letters after the release are a pre-release: 1.0.0-beta.7 < 1.0.0,
//   and beta < rc. A number beats letters in the same place.
// - "+..." is build metadata (a git hash). It doesn't order versions; when
//   everything before it is equal but the hashes differ, the catalog's build
//   counts as newer, since it's a different build of the same version.
.pragma library

function parts(v) {
    const core = String(v || "").split("+")[0].toLowerCase()
    const out = []
    const re = /(\d+)|([a-z]+)/g
    let m
    while ((m = re.exec(core)) !== null)
        out.push(m[1] !== undefined ? { n: parseInt(m[1], 10) } : { s: m[2] })
    return out
}

// < 0 when a is older than b, 0 when the same, > 0 when newer.
function compare(a, b) {
    a = String(a || ""); b = String(b || "")
    if (a === b) return 0
    const x = parts(a), y = parts(b)
    for (let i = 0; i < Math.max(x.length, y.length); i++) {
        const p = x[i], q = y[i]
        if (p === undefined) return q.n !== undefined ? -1 : 1   // 1.0 < 1.0-2, 1.0 > 1.0-beta
        if (q === undefined) return p.n !== undefined ? 1 : -1
        if (p.n !== undefined && q.n !== undefined) { if (p.n !== q.n) return p.n < q.n ? -1 : 1 }
        else if (p.n !== undefined) return 1
        else if (q.n !== undefined) return -1
        else if (p.s !== q.s) return p.s < q.s ? -1 : 1
    }
    return 0
}

// The installed version, compared with what the catalog (or a file) offers.
// An unknown installed version ("") counts as older, so it can be updated.
function isUpdate(installed, offered) {
    if (installed === null || installed === undefined) return false
    if (!installed) return !!offered
    if (!offered || installed === offered) return false
    const c = compare(installed, offered)
    return c < 0 || (c === 0 && installed.split("+")[0] === offered.split("+")[0])
}

// Installed is newer than what's offered (a build the store hasn't caught up with).
function isNewer(installed, offered) {
    return !!installed && !!offered && compare(installed, offered) > 0
}
