#!/usr/bin/env bash
# Artifactory's REST interface over curl, for the jobs that publish: nothing is downloaded to speak to it, so
# nothing runs beside the token that a pin or a checksum would have to vouch for.
#
# Sourced, not run, with bash; a call is a statement of its own, so a failure ends the step. Needs JF_URL (the platform
# URL, an https address without /artifactory), and JF_ACCESS_TOKEN for art_login and every call that sends it. The
# token reaches each curl call as its config on standard input ('-K -'), never in a file and never on a command line:
# neither 'set -x' nor /proc/<pid>/cmdline shows it, and nothing is left on the runner's disk. Tracing is off while the
# token is printed or tested. A token has the form of an access token, 1 to 8192 of A-Z a-z 0-9 . _ ~ + / = -, or it is
# refused; so is every address that is no https one. Every curl call allows https alone, for a redirect too, so neither
# the token nor a file travels in the clear. An upload counts only with a 2xx answer, a redirect is none.
#
# Sourcing it loads this action's pinned.sh, over any pinned.sh the caller sourced before.
#
# Run, not sourced, it is a command line of three subcommands:
#   artifactory.sh probe <url>                  prints the status, only 404, 200 or 206; anything else fails
#   artifactory.sh put <file> <directory url>   with JF_ACCESS_TOKEN in the environment
#   artifactory.sh get <url> <file>             read without a token

# shellcheck source=../porelo-fetch/pinned.sh
. "$(dirname "${BASH_SOURCE[0]}")/../porelo-fetch/pinned.sh" || { return 1 2>/dev/null || exit 1; }

# Refuses to go on without the token, before any call is made, and refuses an address that is no https one.
art_login() {
    art_token || return 1
    art_address
}

# Refuses a missing token, or one with no token's form, saying nothing of its value. The test runs with tracing off.
art_token() {
    local traced=0 refused=0 form='^[A-Za-z0-9._~+/=-]{1,8192}$'
    case $- in *x*) traced=1; set +x ;; esac
    # ':+set' so that a trace shows the word, not the token.
    if [ -z "${JF_ACCESS_TOKEN:+set}" ]; then
        echo "::error::secret JF_ACCESS_TOKEN is not set"
        refused=1
    elif [[ ! $JF_ACCESS_TOKEN =~ $form ]]; then
        echo "::error::secret JF_ACCESS_TOKEN has no token's form"
        refused=1
    fi
    [ "$traced" = 0 ] || set -x
    [ "$refused" = 0 ]
}

# Refuses an address that is no https one, before a call or a wait on one.
art_address() {
    case "${JF_URL:-}" in
        https://?*) ;;
        *)
            echo "::error::variable JF_URL is not an https address"
            return 1
            ;;
    esac
}

# art_https URL: refuses an address that is no https one, before a call or a wait on one; the address is not echoed,
# since a user or a query in it could carry a secret into the log.
art_https() {
    case "${1:-}" in
        https://?*) ;;
        *)
            echo "::error::an address is no https one"
            return 1
            ;;
    esac
}

# art_curl ARGS...: curl with the token's header on standard input, tried again by the rule of pinned_retry. Tracing is
# off while the token is printed.
art_curl() {
    local traced=0 status
    case $- in *x*) traced=1; set +x ;; esac
    # A statement of its own, never a condition: pinned_retry asks for that of a function.
    pinned_retry --attempt "${ART_ATTEMPT:-600}" "Artifactory" art_attempt "$@"
    status=$?
    [ "$traced" = 0 ] || set -x
    return "$status"
}

# One attempt; the header is printed anew each time, since a standard input is spent after the first.
art_attempt() {
    printf 'header = "Authorization: Bearer %s"\n' "$JF_ACCESS_TOKEN" \
        | curl -fsS --proto '=https' --proto-redir '=https' --connect-timeout 30 --speed-limit 1024 --speed-time 60 \
            -K - "$@"
}

# art_upload FILE URL SECONDS: the one upload every put goes through. Both checksums go with the file and Artifactory
# checks the bytes against them; assigned first, so one that cannot be computed stops here instead of sending an empty
# header, which curl drops. Only a 2xx is an upload: curl's -f passes a redirect, which is not followed, so the token
# stays with this host. SECONDS is an attempt's limit, tried again by pinned_retry; 0 is one attempt alone.
art_upload() {
    local sha1 sha256 name status traced=0 ended=0
    name=$(basename "$1")
    sha1=$(sha1sum "$1" | cut -d' ' -f1) && [ -n "$sha1" ] || { echo "::error::no checksum of '$name'"; return 1; }
    sha256=$(sha256sum "$1" | cut -d' ' -f1) && [ -n "$sha256" ] || { echo "::error::no checksum of '$name'"; return 1; }
    case $- in *x*) traced=1; set +x ;; esac
    if [ "$3" = 0 ]; then
        status=$(art_attempt -o /dev/null -w '%{http_code}\n' -T "$1" \
            -H "X-Checksum-Sha1: $sha1" -H "X-Checksum-Sha256: $sha256" "$2") || ended=1
    else
        status=$(pinned_retry --attempt "$3" "the upload of $name" art_attempt -o /dev/null -w '%{http_code}\n' \
            -T "$1" -H "X-Checksum-Sha1: $sha1" -H "X-Checksum-Sha256: $sha256" "$2") || ended=1
    fi
    [ "$traced" = 0 ] || set -x
    [ "$ended" = 0 ] || return 1
    # A failed attempt prints its code too; the last one counts.
    status=${status##*$'\n'}
    case $status in
        2??) ;;
        *)
            echo "::error::Artifactory answered $status to the upload of $name, not a 2xx"
            return 1
            ;;
    esac
}

# art_read URL FILE: the address read as an installer reads it, without a token, into FILE; prints the HTTP status. A 4xx
# is an answer; a 5xx or no answer is tried again.
art_read() {
    art_https "$1" || return 1
    pinned_retry --attempt 120 "$1" art_read_attempt "$1" "$2"
}

art_read_attempt() {
    local code
    code=$(curl -sSL --proto '=https' --proto-redir '=https' --connect-timeout 30 --speed-limit 1024 --speed-time 60 \
        -o "$2" -w '%{http_code}' "$1") || return 1
    case "$code" in 5??) echo "::warning::$1 answered HTTP $code" >&2; return 1 ;; esac
    echo "$code"
}

# art_asked FILE URL: one attempt to ask whether a file is there, without a login. A 200 or a 404 answers it, into the
# given file; anything else is no answer, so the caller's pinned_retry asks again.
art_asked() {
    art_https "$2" || return 1
    curl -sSL --proto '=https' --proto-redir '=https' --connect-timeout 30 -o /dev/null -w '%{http_code}' "$2" > "$1" \
        || return 1
    case "$(cat "$1")" in
        200 | 404) return 0 ;;
        *)
            echo "Artifactory answered HTTP $(cat "$1") to $2" >&2
            return 1
            ;;
    esac
}

# art_put FILE TARGET [PROPERTIES]: uploads FILE to TARGET, a path in a repository; a TARGET ending in '/' takes
# the file's own name, as 'jf rt upload --flat=true' did. PROPERTIES are 'key=value' joined by ';', set with the
# upload - a Debian package needs deb.distribution, deb.component and deb.architecture, or it is stored and never
# indexed. Both checksums travel with it, and Artifactory refuses an upload whose bytes do not match them.
art_put() {
    art_file="$1" art_target="$2" art_props="${3:-}"
    art_login || return 1
    [ -f "$art_file" ] || { echo "::error::no file '$art_file' to upload"; return 1; }
    case "$art_target" in */) art_target="$art_target$(basename "$art_file")" ;; esac
    art_upload "$art_file" "${JF_URL%/}/artifactory/${art_target}${art_props:+;$art_props}" "${ART_ATTEMPT:-600}" \
        || return 1
    echo "  put   $art_target"
}

# art_api METHOD PATH: a call to the REST interface, PATH starting with '/'; prints the answer.
art_api() {
    art_login || return 1
    art_curl -X "$1" "${JF_URL%/}/artifactory$2"
}

# art_path_read PATH FILE: a file of a repository everybody reads, once and bounded, without a token; a 4xx or a 5xx
# fails, and the caller tries again.
art_path_read() {
    curl -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 30 --max-time 60 \
        -o "$2" "${JF_URL%/}/artifactory/$1"
}

# art_unreleased FILE PACKAGE...: refuses a .deb the releases index names already. An index that cannot be read is a
# failure, never 'not released'. FILE is where the index is kept.
art_unreleased() {
    local index="$1" deb name
    shift
    [ $# -gt 0 ] || { echo "::error::no package to look for in the releases index"; return 1; }
    art_address || return 1
    rm -f "$index"
    pinned_retry --attempt 120 "the releases index" \
        art_path_read porelo-dist-deb/dists/releases/main/binary-amd64/Packages "$index" || return 1
    # An answer without a file, or an empty one, is no index.
    [ -s "$index" ] || { echo "::error::the releases index is empty"; return 1; }
    for deb in "$@"; do
        name=$(dpkg-deb -f "$deb" Package) || return 1
        [ -n "$name" ] || { echo "::error::$deb names no package"; return 1; }
        if grep -qxF "Filename: pool/main/p/$name/$(basename "$deb")" "$index"; then
            echo "$(basename "$deb") is released already"
            return 1
        fi
    done
}

# art_ask ANSWER ARGS...: asks by curl into the file ANSWER, tried again by the rule of pinned_retry while there is no
# answer, a 5xx or a 429. Any other answer, a 404 too, is the caller's to judge: its code is in ANSWER.status. With
# ART_TOKEN=1 the request carries the token. An argument that is an address must be an https one.
art_ask() {
    local answer=$1 traced=0 status arg
    shift
    rm -f "$answer" "$answer.status"
    for arg in "$@"; do
        case $arg in
            https://*) ;;
            [A-Za-z]*://*) art_https "$arg" || return 1 ;;
        esac
    done
    if [ "${ART_TOKEN:-}" = 1 ]; then
        art_token || return 1
    fi
    case $- in *x*) traced=1; set +x ;; esac
    # A statement of its own, never a condition: pinned_retry asks for that of a function.
    pinned_retry --attempt "${ART_ATTEMPT:-150}" "Artifactory" art_ask_attempt "$answer" "$@"
    status=$?
    [ "$traced" = 0 ] || set -x
    return "$status"
}

# One attempt; the header is printed anew each time, since a standard input is spent after the first.
art_ask_attempt() {
    local answer=$1 code
    shift
    # A transfer curl did not finish is no answer, whatever status it printed; returned here, not left to errexit,
    # which a caller's condition switches off.
    code="$(art_header | curl -sS --proto =https --proto-redir =https --connect-timeout 30 --speed-limit 1024 \
        --speed-time 60 -K - -o "$answer" -w '%{http_code}' "$@")" || {
        echo "::warning::Artifactory's answer broke off (curl $?)" >&2
        return 1
    }
    printf '%s' "$code" >"$answer.status"
    case $code in
        5?? | 429 | 000)
            echo "::warning::Artifactory answered $code: $(head -c 300 "$answer" 2>/dev/null)" >&2
            return 1
            ;;
    esac
}

art_header() {
    if [ "${ART_TOKEN:-}" = 1 ]; then
        printf 'header = "Authorization: Bearer %s"\n' "$JF_ACCESS_TOKEN"
    fi
}

# artifactory_put FILE FOLDER [PROPERTIES]: FOLDER is a repository folder ending in '/'.
artifactory_put() {
    art_login || return 1
    echo "  put   $2$(basename "$1")"
    art_upload "$1" "${JF_URL%/}/artifactory/$2$(basename "$1")${3:+;$3}" "${ARTIFACTORY_ATTEMPT:-120}"
}

# index_read URL FILE: the index into FILE by the rule of pinned_retry; an index that does not exist (404) leaves FILE
# empty, and every other answer fails once the rule gives up, so an outage never reads as "not listed". A statement of
# its own, never a condition: pinned_retry asks for that of a function.
index_read() {
    art_https "$1" || return 1
    pinned_retry --attempt "${INDEX_ATTEMPT:-120}" "$1" index_attempt "$1" "$2"
}

index_attempt() {
    local code
    code=$(curl -sSL --proto '=https' --proto-redir '=https' --connect-timeout 30 --speed-limit 1024 --speed-time 60 \
        -o "$2" -w '%{http_code}' "$1") || return $?
    case $code in
        200) ;;
        404) : > "$2" ;;
        *)
            echo "::warning::$1 answered HTTP $code" >&2
            return 1
            ;;
    esac
}

# The command line, only when the file is run: one call each, one attempt, the caller's pinned_retry covering the whole
# call so that every attempt opens its own standard input.
art_cli() {
    local status
    case ${1:-} in
        probe)
            art_https "${2:-}" || return 1
            status="$(curl -sSL --proto '=https' --proto-redir '=https' -o /dev/null -w '%{http_code}' -r 0-0 \
                --connect-timeout 30 "$2")" || status=000
            case "$status" in
                404 | 200 | 206) echo "$status" ;;
                *) echo "$2 answered $status" >&2; return 1 ;;
            esac
            ;;
        put)
            art_token || return 1
            art_https "${3:-}" || return 1
            [ -f "$2" ] || { echo "::error::no file '$2' to upload"; return 1; }
            art_upload "$2" "$3$(basename "$2")" 0 || return 1
            echo "  put   $3$(basename "$2")"
            ;;
        get)
            art_https "${2:-}" || return 1
            curl -fsSL --proto '=https' --proto-redir '=https' -o "$3" --connect-timeout 30 --speed-limit 1024 \
                --speed-time 60 "$2"
            ;;
        *)
            echo "usage: artifactory.sh probe <url> | put <file> <directory url> | get <url> <file>" >&2
            return 2
            ;;
    esac
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
    set -euo pipefail
    art_cli "$@"
fi
