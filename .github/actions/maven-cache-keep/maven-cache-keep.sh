#!/bin/bash
# The steps of maven-cache-keep that hold logic, run by action.yml as 'bash "$GITHUB_ACTION_PATH/maven-cache-keep.sh"
# <step>' and by MavenCacheKeepTest alike. Each step reads its input from the environment and writes its answer to
# $GITHUB_OUTPUT.
#
#   check    Refuses a job status (JOB_STATUS) that is none of success, failure, cancelled and skipped.
#   fetched  Whether this job fetched a jar or a pom into the Maven repository after pinned-jdk restored it, after
#            removing this repository's own modules from it; writes 'save'.
#   drop     Deletes every version directory of the Maven repository in which this job read no file; a runner that
#            records no reads keeps the repository whole.
set -eu

refuse() {
    echo "::error::the input $1 $2"
    exit 1
}

check() {
    # find's -printf and the reads it goes by are Linux' own.
    if [ "$(uname -s)" != Linux ]; then
        echo "::error::the Maven repository is saved on Linux alone, and this runner is $(uname -s); a job here restores it and saves none"
        exit 1
    fi
    case "${JOB_STATUS-}" in
    success | failure | cancelled | skipped) ;;
    *) refuse job-status "must be success, failure, cancelled or skipped" ;;
    esac
}

fetched() {
    local repository=$HOME/.m2/repository
    local marker=$HOME/.m2/porelo-cache-restored
    local pom version first
    if [ ! -f "$marker" ]; then
        echo "pinned-jdk did not restore the Maven repository in this job: nothing saved"
        echo "save=false" >>"$GITHUB_OUTPUT"
        return 0
    fi
    # This repository's own modules, at the version its root pom names, which every build installs anew;
    # porelo-parent and the porelo libraries of other versions stay.
    version=
    for pom in pom.xml build/pom.xml; do
        if [ -f "$pom" ]; then
            version=$(sed -n '/<\/parent>/,$ s:^ *<version>\([^<]*\)</version>.*:\1:p' "$pom" | head -1) || version=
            break
        fi
    done
    if [[ ! $version =~ ^[A-Za-z0-9_-][A-Za-z0-9._-]*$ ]]; then
        echo "::warning::the root pom names no version; this repository's own modules stay in the cache"
    elif [ -L "$repository/org" ] || [ -L "$repository/org/fuin" ] || [ -L "$repository/org/fuin/porelo" ]; then
        echo "::warning::the Maven repository holds a link where org/fuin/porelo lies; this repository's own modules stay in the cache"
    else
        find "$repository/org/fuin/porelo" -mindepth 2 -maxdepth 2 -type d -name "$version" \
            -exec rm -rf {} + 2>/dev/null || true
    fi
    # By status-change time: Maven dates a downloaded file by the server's Last-Modified.
    # A cache that cannot be read whole is not saved, and never fails the job: it is only a cache.
    if ! first=$(find "$repository" -type f \( -name '*.jar' -o -name '*.pom' \) -cnewer "$marker" \
        -print -quit); then
        echo "::warning::the Maven repository could not be read whole: nothing saved"
        echo "save=false" >>"$GITHUB_OUTPUT"
    elif [ -n "$first" ]; then
        echo "fetched after the restore, among others: ${first#"$repository"/}"
        echo "save=true" >>"$GITHUB_OUTPUT"
    else
        echo "nothing fetched after the restore: nothing saved"
        echo "save=false" >>"$GITHUB_OUTPUT"
    fi
}

drop() {
    local repository=$HOME/.m2/repository
    local probe=$HOME/.m2/porelo-atime-probe
    local since=${PORELO_MAVEN_CACHE_SINCE-}
    local before read_dirs
    [[ $since =~ ^[0-9]+$ ]] || refuse PORELO_MAVEN_CACHE_SINCE "is not a number of seconds"
    # A write gives a file the time of now on any file system; only a read of the probe says reads count.
    cat "$probe" >/dev/null 2>&1 || true
    if [ -z "$(find "$probe" -newerat "@$since" 2>/dev/null)" ]; then
        rm -f "$probe"
        echo "::warning::this runner records no reads in the Maven repository; it is kept whole"
        return 0
    fi
    rm -f "$probe"
    # A version's directory is kept whole when any file in it was read: Maven reads its _remote.repositories
    # or pom and only asks whether the jar exists, which records no read of the jar.
    before=$(du -sm "$repository" | cut -f1)
    read_dirs=$(mktemp)
    find "$repository" -type f -newerat "@$since" -printf '%h\n' | sort -u >"$read_dirs"
    find "$repository" -type f -printf '%h\n' | sort -u | comm -23 - "$read_dirs" |
        while IFS= read -r unread; do find "$unread" -maxdepth 1 -type f -delete; done
    rm -f "$read_dirs"
    find "$repository" -mindepth 1 -type d -empty -delete
    echo "the Maven repository keeps what this job read: $before MB, now $(du -sm "$repository" | cut -f1) MB"
}

case "${1-}" in
check | fetched | drop) "$1" ;;
*) refuse step "'${1-}' is none of check, fetched and drop" ;;
esac
