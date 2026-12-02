# shellcheck shell=bash
# A container image pinned by digest, fetched under the rule of pinned.sh beside this file and kept as an OCI archive
# named by its digest, which an action caches and a machine or a runner loads into podman or docker:
#
#   porelo-image.sh fetch <reference> <directory>
#   porelo-image.sh load <reference> <directory> [--tag <name>]
#
# A reference is <registry>/<path>@sha256:<64 hex>, with a tag before the @ if the person wants one beside it; the tag
# is dropped for the fetch, since the digest says which bytes. A tag alone, or anything that does not match whole, is
# refused before any program runs. The archive is <directory>/<digest hex>.tar and holds the image's whole index
# (skopeo copy --all), so the digest stays the index's own; a single platform would carry another digest.
# fetch keeps an archive already there that checks against the digest and reaches nothing. Otherwise it asks the
# registry of the reference first, 3 attempts within 600 s, then the second source at once: the Artifactory repository
# porelo-images, read without a token, as <mirror>/<registry>/<path>@sha256:<digest>. PORELO_IMAGE_MIRROR names another
# mirror, a host[:port] with an optional path, or none when it is set empty. A copy is taken only when the archive
# itself holds the asked digest, never on skopeo's word, and is moved into place whole. Neither source serving it
# fails, naming the image and both sources. No credential is read or passed.
# load checks the archive again, loads it into podman, else docker, and gives it the name asked for. podman keeps the
# index digest, so <repository>@sha256:<digest> answers; docker keeps it only where its image store is containerd's, and
# otherwise loads the platform's image under another digest, which load says and does not fail on.

# shellcheck source=pinned.sh
. "$(dirname "${BASH_SOURCE[0]}")/pinned.sh"

# The repository's own host: through the platform's a pull without a login ends in a refused token.
pinned_image_mirror=fuinorg-porelo-images.jfrog.io

image_error() { # <message>
    echo "::error::porelo-image: $*" >&2
}

image_parse() { # <reference>: sets image_host, image_repository and image_hex, or fails before anything is run
    local reference=$1 without
    local name='[a-z0-9]+([._-]+[a-z0-9]+)*'
    local host='[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:[0-9]+)?'
    local tag='(:[A-Za-z0-9_][A-Za-z0-9._-]{0,127})?'
    image_host=${reference%%/*}
    # A first part without a dot or a port is a path on Docker Hub, which the reference must name.
    if [[ ! $reference =~ ^$host/$name(/$name)*$tag@sha256:[0-9a-f]{64}$ ]] ||
        [[ $image_host != *[.:]* && $image_host != localhost ]]; then
        image_error "'$reference' is no <registry>/<path>@sha256:<64 hex>, so it is not fetched"
        return 1
    fi
    image_hex=${reference##*@sha256:}
    without=${reference%@*}
    image_tagged=
    image_repository=$without
    # A port in the host is no tag: only a colon after the last slash is.
    if [[ ${without##*/} == *:* ]]; then
        image_tagged=$without
        image_repository=${without%:*}
    fi
}

image_mirror() { # the second source's base, or nothing; fails on a base that is no host with a path
    local mirror=${PORELO_IMAGE_MIRROR-$pinned_image_mirror}
    if [ -n "$mirror" ] && [[ ! $mirror =~ ^[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:[0-9]+)?(/[a-z0-9]+([._-]+[a-z0-9]+)*)*$ ]]; then
        image_error "PORELO_IMAGE_MIRROR is no host[:port][/path]"
        return 1
    fi
    echo "$mirror"
}

image_checked() { # <archive> <hex>: succeeds when the archive is a file, no link, whose index lists this digest alone
    # and whose blob of that name has it as its own sha256
    local archive=$1 hex=$2
    [ -f "$archive" ] && [ ! -L "$archive" ] || return 1
    (image_listing "$archive" "$hex")
}

image_listing() { # <archive> <hex>: image_checked's reading, in a shell of its own for its pipefail
    local archive=$1 hex=$2 listed blob
    set -o pipefail
    listed=$(tar --extract --to-stdout --wildcards --no-anchored --file "$archive" index.json 2>/dev/null |
        grep -o '"digest"[[:space:]]*:[[:space:]]*"[^"]*"' | sed -E 's/.*:[[:space:]]*"([^"]*)"$/\1/' | sort -u) ||
        return 1
    [ "$listed" = "sha256:$hex" ] || return 1
    blob=$(tar --extract --to-stdout --wildcards --no-anchored --file "$archive" "blobs/sha256/$hex" 2>/dev/null |
        sha256sum | cut -d' ' -f1) || return 1
    [ "$blob" = "$hex" ]
}

image_loopback() { # <host>: succeeds for a registry on this machine, which has no certificate
    case $1 in localhost | localhost:* | 127.0.0.1 | 127.0.0.1:* | \[::1\] | \[::1\]:*) return 0 ;; esac
    return 1
}

image_copy() { # <first|second> <source> <archive> <start>: one source tried by the rule, whole or not at all
    local role=$1 source=$2 archive=$3 start=$4 attempts=$pinned_attempts deadline=900 attempt=1 elapsed most wait \
        status tls=
    if [ "$role" = first ]; then
        attempts=$pinned_first_attempts
        deadline=$pinned_first_deadline
    fi
    image_loopback "${source%%/*}" && tls=--src-tls-verify=false
    while :; do
        # An attempt ends by its source's deadline, with 30 s for one that starts on it.
        elapsed=$(($(pinned_now) - start))
        most=$((deadline - elapsed))
        [ "$most" -ge 30 ] || most=30
        [ "$most" -le "$pinned_attempt" ] || most=$pinned_attempt
        rm -f "$archive"
        status=0
        # No credential: the registry and the mirror are read as anybody reads them.
        pinned_attempted "$most" skopeo copy --quiet --all --preserve-digests --src-no-creds ${tls:+"$tls"} \
            "docker://$source" "oci-archive:$archive" </dev/null || status=$?
        [ "$status" -ne 0 ] || return 0
        elapsed=$(($(pinned_now) - start))
        if [ "$attempt" -ge "$attempts" ] || ! wait=$(pinned_pause "$attempt" "$elapsed" "$deadline"); then
            echo "::warning::$source not copied (exit $status); given up after $attempt of at most $attempts" \
                "attempts in $elapsed s" >&2
            return 1
        fi
        echo "::warning::$source not copied (exit $status) on attempt $attempt of $attempts; trying again in" \
            "$wait s" >&2
        sleep "$wait"
        attempt=$((attempt + 1))
    done
}

image_fetch() { # <reference> <directory>
    local reference=$1 directory=$2 image_host image_hex image_repository image_tagged mirror first second='' archive work \
        start status=1
    image_parse "$reference" || return 1
    mirror=$(image_mirror) || return 1
    archive=$directory/$image_hex.tar
    # A link is no cached archive: it would hand over whatever it points at.
    if image_checked "$archive" "$image_hex"; then
        echo "$archive taken from the cache, checked against sha256:$image_hex" >&2
        return 0
    fi
    if ! command -v skopeo >/dev/null 2>&1; then
        image_error "skopeo is not installed, and $archive is not there to keep"
        return 1
    fi
    first=$image_repository@sha256:$image_hex
    [ -z "$mirror" ] || second=$mirror/$first
    mkdir -p "$directory" || return 1
    work=$(mktemp -d "$directory/.$image_hex.XXXXXX") || return 1
    start=$(pinned_now) || {
        rm -rf "$work"
        return 1
    }
    if image_fetched first "$first" "$work/image.tar" "$start"; then
        status=0
    elif [ -n "$second" ] && image_fetched second "$second" "$work/image.tar" "$start"; then
        status=0
    fi
    # One rename, so no reader sees half an archive; -T replaces a link in the name, never what it points at.
    if [ "$status" -eq 0 ] && mv -fT "$work/image.tar" "$archive"; then
        rm -rf "$work"
        echo "$archive taken, checked against sha256:$image_hex" >&2
        return 0
    fi
    rm -rf "$work"
    image_error "$first is served by neither $first nor ${second:-a second source, which is turned off}"
    return 1
}

image_fetched() { # <first|second> <source> <archive> <start>: the source's copy, checked against the asked digest
    image_copy "$@" || return 1
    if ! image_checked "$3" "$image_hex"; then
        echo "::warning::$2 holds something other than sha256:$image_hex" >&2
        rm -f "$3"
        return 1
    fi
}

image_load() { # <reference> <directory> [--tag <name>]
    local reference=$1 directory=$2 name='' archive runtime loaded shown image_host image_hex image_repository image_tagged
    shift 2
    if [ "${1:-}" = --tag ]; then
        name=${2:-}
        [[ $name =~ ^[A-Za-z0-9][A-Za-z0-9._:/-]*$ ]] ||
            {
                image_error "--tag takes an image name, not '$name'"
                return 1
            }
        shift 2
    fi
    [ "$#" -eq 0 ] || {
        image_error "load takes <reference> <directory> [--tag <name>] alone"
        return 1
    }
    image_parse "$reference" || return 1
    archive=$directory/$image_hex.tar
    image_checked "$archive" "$image_hex" || {
        image_error "$archive is not an archive of sha256:$image_hex"
        return 1
    }
    if command -v podman >/dev/null 2>&1; then
        runtime=podman
    elif command -v docker >/dev/null 2>&1; then
        runtime=docker
    else
        image_error "neither podman nor docker is installed"
        return 1
    fi
    loaded=$("$runtime" load --input "$archive" </dev/null) || {
        image_error "$runtime could not load $archive"
        return 1
    }
    # The last line names the image: by its name, or by its id when it has none.
    shown=$(printf '%s\n' "$loaded" | sed -n 's/^Loaded image[^:]*: //p' | tail -n 1)
    [ -n "$shown" ] || {
        image_error "$runtime named no loaded image: $loaded"
        return 1
    }
    [ -n "$name" ] || name=$image_tagged
    [ -z "$name" ] || "$runtime" tag "$shown" "$name" || {
        image_error "$runtime could not name the image $name"
        return 1
    }
    # A digest answers only under a repository the image has a name in.
    case $name in
        "$image_repository":*) ;;
        *)
            "$runtime" tag "$shown" "$image_repository:porelo-${image_hex:0:12}" || {
                image_error "$runtime could not name the image $image_repository:porelo-${image_hex:0:12}"
                return 1
            }
            ;;
    esac
    if "$runtime" image inspect "$image_repository@sha256:$image_hex" >/dev/null 2>&1; then
        echo "$image_repository@sha256:$image_hex loaded into $runtime" >&2
    elif [ "$runtime" = podman ]; then
        image_error "podman loaded $archive but $image_repository@sha256:$image_hex does not answer"
        return 1
    else
        echo "::warning::docker loaded $archive, but $image_repository@sha256:$image_hex does not answer: its image" \
            "store keeps the platform's digest, not the index's" >&2
    fi
}

porelo_image() {
    case ${1:-} in
    fetch)
        [ "$#" -eq 3 ] || {
            image_error "usage: fetch <reference> <directory>"
            return 1
        }
        image_fetch "$2" "$3"
        ;;
    load)
        [ "$#" -ge 3 ] || {
            image_error "usage: load <reference> <directory> [--tag <name>]"
            return 1
        }
        shift
        image_load "$@"
        ;;
    *)
        image_error "usage: porelo-image.sh fetch|load ..."
        return 1
        ;;
    esac
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
    porelo_image "$@"
fi
