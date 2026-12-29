# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Derive a read-only adjacent-cue property over the pinned mpv subtitle decoders."""
import importlib.util
import json
import shutil
from pathlib import Path

spec = importlib.util.spec_from_file_location('stream_tags', Path(__file__).with_name('stream-tags.py'))
tags = importlib.util.module_from_spec(spec)
spec.loader.exec_module(tags)

DIRECTORY = 'mpv-bitmap-cues'
PROPERTY = 'mpvtv-sub-cue'
RECORD = 'MPVTV_SUBTITLE_CUES_PATCH.json'
C_FILES = ('player/command.c', 'sub/dec_sub.c', 'sub/sd_ass.c', 'sub/sd_lavc.c')
UPSTREAM = {
    'player/command.c': tags.UPSTREAM_SHA256,
    'sub/dec_sub.c': 'c296e5873c13faaa99d09a49801e655256be25f18c517f15ceb6c1ebcd8149cc',
    'sub/dec_sub.h': '1f0c4cb912b1d75383f477b2535145fc682cf1098d743b6560ae9131042ff501',
    'sub/sd_ass.c': '8d1c791199c20a21f6d213b7f84f783d149712b75703b7c6a6c8c8cec33f3748',
    'sub/sd_lavc.c': '8941bcd1a9c36228674dccb65b1838b76f9d1dfc5b11f35dc43db8a67275f20c',
}

PROPERTY_CODE = r'''/* mpvTV: consult an active decoder without seeking or changing its delay. */
static int mp_property_mpvtv_sub_cue(void *ctx, struct m_property *prop,
                                     int action, void *arg)
{
    if (action != M_PROPERTY_KEY_ACTION)
        return M_PROPERTY_NOT_IMPLEMENTED;
    struct m_property_action_arg *query = arg;
    if (query->action == M_PROPERTY_GET_TYPE)
        return m_property_int64_ro(query->action, query->arg, 0);
    if (query->action != M_PROPERTY_GET)
        return M_PROPERTY_NOT_IMPLEMENTED;

    bstr direction, fields, track_id, position, rest;
    if (!bstr_split_tok(bstr0(query->key), "/", &direction, &fields) ||
        !bstr_split_tok(fields, "/", &track_id, &position))
        return M_PROPERTY_UNAVAILABLE;
    bool next = bstr_equals0(direction, "next");
    if (!next && !bstr_equals0(direction, "previous"))
        return M_PROPERTY_UNAVAILABLE;

    long long id = bstrtoll(track_id, &rest, 10);
    if (id <= 0 || id > INT_MAX || rest.len)
        return M_PROPERTY_UNAVAILABLE;
    long long ms = bstrtoll(position, &rest, 10);
    // The millisecond clock fits exactly in a double at this bound.
    if (!position.len || position.len > 15 || ms < 0 || rest.len)
        return M_PROPERTY_UNAVAILABLE;

    MPContext *mpctx = ctx;
    if (!mpctx->playback_initialized)
        return M_PROPERTY_UNAVAILABLE;
    for (int slot = 0; slot < MAX_PTRACKS; slot++) {
        struct track *track = mpctx->current_track[slot][STREAM_SUB];
        if (!track || !track->d_sub || track->user_tid != id)
            continue;
        struct mpvtv_sub_cue cue = {.pts = ms / 1000.0, .next = next};
        if (sub_control(track->d_sub, SD_CTRL_MPVTV_ADJACENT, &cue) != CONTROL_OK ||
            !isfinite(cue.pts) || cue.pts >= 1e12)
            return M_PROPERTY_UNAVAILABLE;
        int64_t target = (int64_t)ceil(MPMAX(0, cue.pts) * 1000.0 - 1e-6);
        if (next ? target <= ms : target >= ms)
            return M_PROPERTY_UNAVAILABLE;
        return m_property_int64_ro(query->action, query->arg, target);
    }
    return M_PROPERTY_UNAVAILABLE;
}

'''

DECODER_CODE = '''    case SD_CTRL_MPVTV_ADJACENT: {
        struct mpvtv_sub_cue *cue = arg;
        if (sub->play_dir != 1 || !sub->sd->driver->control)
            break;
        cue->pts = pts_to_subtitle(sub, cue->pts);
        if (!isfinite(cue->pts))
            break;
        r = sub->sd->driver->control(sub->sd, cmd, cue);
        if (r == CONTROL_OK)
            cue->pts = pts_from_subtitle(sub, cue->pts);
        break;
    }
'''

SEARCH_HEADER = '''struct mpvtv_sub_cue {
    double pts;
    bool next;
};

struct mpvtv_cue_search {
    double now;
    double best;
    double preceding;
    double active_start;
    int active_count;
    bool next;
};

struct mpvtv_cue_search mpvtv_cue_search_begin(const struct mpvtv_sub_cue *cue);
void mpvtv_cue_search_add(struct mpvtv_cue_search *search, double start, double end);
int mpvtv_cue_search_result(const struct mpvtv_cue_search *search,
                             struct mpvtv_sub_cue *cue);

'''

SEARCH_CODE = '''/* Decoders supply their cached intervals in subtitle seconds. */
struct mpvtv_cue_search mpvtv_cue_search_begin(const struct mpvtv_sub_cue *cue)
{
    return (struct mpvtv_cue_search){
        .now = cue->pts, .next = cue->next,
        .best = cue->next ? INFINITY : -INFINITY,
        .preceding = -INFINITY, .active_start = -INFINITY,
    };
}

void mpvtv_cue_search_add(struct mpvtv_cue_search *search, double start, double end)
{
    if (start == MP_NOPTS_VALUE || !isfinite(start) || !(end > start))
        return;
    if (search->next) {
        if (start > search->now && start < search->best)
            search->best = start;
        return;
    }
    if (start < search->now && start > search->best) {
        search->preceding = search->best;
        search->best = start;
    } else if (start < search->best && start > search->preceding) {
        search->preceding = start;
    }
    if (start <= search->now && search->now < end) {
        search->active_start = start;
        search->active_count++;
    }
}

int mpvtv_cue_search_result(const struct mpvtv_cue_search *search,
                             struct mpvtv_sub_cue *cue)
{
    double best = search->best;
    // Skip the sole active cue even when there is no distinct earlier cue.
    if (!search->next && search->active_count == 1 && best == search->active_start)
        best = search->preceding;
    if (!isfinite(best))
        return CONTROL_FALSE;
    cue->pts = best;
    return CONTROL_OK;
}

'''

ASS_CODE = '''    case SD_CTRL_MPVTV_ADJACENT: {
        struct mpvtv_sub_cue *cue = arg;
        if (!ctx->ass_track)
            return CONTROL_UNKNOWN;
        struct mpvtv_cue_search search = mpvtv_cue_search_begin(cue);
        for (int n = 0; n < ctx->ass_track->n_events; n++) {
            const ASS_Event *event = &ctx->ass_track->events[n];
            mpvtv_cue_search_add(&search, event->Start / 1000.0,
                                  ((double)event->Start + event->Duration) / 1000.0);
        }
        return mpvtv_cue_search_result(&search, cue);
    }
'''

BITMAP_CODE = '''    case SD_CTRL_MPVTV_ADJACENT: {
        struct mpvtv_sub_cue *cue = arg;
        struct mpvtv_cue_search search = mpvtv_cue_search_begin(cue);
        // The normal decoder records visible starts, omitting clear packets.
        // Scan the cache in place so a query does not sort or extend it.
        for (int n = 0; n < priv->num_seekpoints; n++) {
            const struct seekpoint *event = &priv->seekpoints[n];
            double end = event->endpts == MP_NOPTS_VALUE ? INFINITY : event->endpts;
            mpvtv_cue_search_add(&search, event->pts, end);
        }
        return mpvtv_cue_search_result(&search, cue);
    }
'''


def insert(text, anchor, extension):
    if text.count(anchor) != 1:
        raise RuntimeError('Pinned subtitle cue insertion point differs: ' + anchor)
    return text.replace(anchor, extension + anchor)


def expected(source):
    for name, digest in UPSTREAM.items():
        if tags.sha((source / name).read_bytes()) != digest:
            raise RuntimeError('Pinned subtitle cue input differs: ' + name)
    stream = tags.record(source)
    patched = tags.patched_files(source)
    command = insert(patched['player/command.c'].decode(), 'static int mp_property_sub_start(', PROPERTY_CODE)
    command = insert(command, '    {"sub-start", mp_property_sub_start,',
                     '    {"mpvtv-sub-cue", mp_property_mpvtv_sub_cue},\n')
    patched['player/command.c'] = command.encode()
    mod_sub = '/* Modified 2026-12-29 by kvelzer for mpvTV: readonly adjacent subtitle cue lookup. */\n'
    decoder = mod_sub + (source / 'sub/dec_sub.c').read_text()
    decoder = insert(decoder, 'static void update_subtitle_speed(', SEARCH_CODE)
    patched['sub/dec_sub.c'] = insert(decoder, '    case SD_CTRL_SUB_STEP: {\n', DECODER_CODE).encode()
    header = mod_sub + (source / 'sub/dec_sub.h').read_text()
    header = insert(header, 'enum sd_ctrl {\n', SEARCH_HEADER)
    patched['sub/dec_sub.h'] = insert(header, '    SD_CTRL_SET_ANIMATED_CHECK,\n',
                                    '    SD_CTRL_MPVTV_ADJACENT,\n').encode()
    for name, implementation in (('sub/sd_ass.c', ASS_CODE), ('sub/sd_lavc.c', BITMAP_CODE)):
        patched[name] = insert(mod_sub + (source / name).read_text(), '    case SD_CTRL_SUB_STEP: {\n',
                               implementation).encode()
    cue = {'kind': 'readonly_decoded_ass_and_bitmap_cue_starts', 'generator_sha256': tags.sha(Path(__file__).read_bytes()),
           'upstream_files': UPSTREAM, 'derived_files': {name: tags.sha(patched[name]) for name in UPSTREAM},
           'property': PROPERTY + '/{direction}/{track_id}/{video_ms}', 'write_support': False}
    return stream, cue, patched


def prepare(source, directory):
    if directory.exists():
        return verify(source, directory)
    stream, cue, patched = expected(source)
    temporary = directory.with_name(directory.name + '.preparing')
    if temporary.exists():
        raise RuntimeError('Previous mpv derivation staging exists: ' + str(temporary))
    temporary.mkdir(parents=True)
    for name, identity in stream['upstream_inventory'].items():
        dst = temporary / name
        dst.parent.mkdir(parents=True, exist_ok=True)
        if identity['kind'] == 'symlink':
            dst.symlink_to(identity['target'])
        elif name in patched:
            dst.write_bytes(patched[name])
        else:
            shutil.copy2(source / name, dst)
    (temporary / RECORD).write_text(json.dumps(cue, indent=2) + '\n')
    verify(source, temporary)
    temporary.rename(directory)
    return stream, cue


def verify(source, directory):
    stream, cue, patched = expected(source)
    if json.loads((directory / RECORD).read_bytes()) != cue:
        raise RuntimeError('Subtitle cue derivation record differs')
    entries = {str(p.relative_to(directory)) for p in directory.rglob('*') if p.is_file() or p.is_symlink()}
    if entries != set(stream['upstream_inventory']) | {RECORD}:
        raise RuntimeError('Derived mpv source inventory differs')
    for name, identity in stream['upstream_inventory'].items():
        path = directory / name
        if identity['kind'] == 'symlink':
            valid = path.is_symlink() and str(path.readlink()) == identity['target']
        else:
            digest = tags.sha(patched[name]) if name in patched else identity['sha256']
            valid = not path.is_symlink() and tags.sha(path.read_bytes()) == digest
        if not valid:
            raise RuntimeError('Derived mpv input differs: ' + name)
    return stream, cue
