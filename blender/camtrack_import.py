bl_info = {
    "name": "CamTrack Import",
    "author": "kintil555",
    "version": (1, 0, 0),
    "blender": (4, 2, 0),
    "location": "Movie Clip Editor > Sidebar > CamTrack",
    "description": "Import 2D tracks recorded by the CamTrack Android app as Blender motion tracking markers",
    "category": "Video Tools",
}

import bisect
import json
import math

import bpy
from bpy.props import BoolProperty, FloatProperty, IntProperty, StringProperty
from bpy_extras.io_utils import ImportHelper


def load_session(path):
    with open(path, "r", encoding="utf-8") as f:
        data = json.load(f)
    if data.get("format") != "camtrack":
        raise ValueError("Not a CamTrack JSON file")
    return data


def _interp(ts, xs, ys, t):
    """Linear interpolation of (x, y) at time t. ts is sorted ascending."""
    i = bisect.bisect_left(ts, t)
    if i <= 0:
        return xs[0], ys[0]
    if i >= len(ts):
        return xs[-1], ys[-1]
    t0, t1 = ts[i - 1], ts[i]
    a = 0.0 if t1 == t0 else (t - t0) / (t1 - t0)
    return xs[i - 1] + (xs[i] - xs[i - 1]) * a, ys[i - 1] + (ys[i] - ys[i - 1]) * a


def _segments(ts, max_gap):
    """Index ranges (a, b) of ts without a time gap larger than max_gap seconds."""
    out, a = [], 0
    for i in range(1, len(ts) + 1):
        if i == len(ts) or ts[i] - ts[i - 1] > max_gap:
            if i - a >= 2:
                out.append((a, i))
            a = i
    return out


def import_tracks(clip, data, offset=0, min_length=10, prefix="CT_", pattern_px=12.0):
    """Create tracks with one marker per video frame. Returns the number of tracks created.

    JSON x/y are upright-normalized with origin top-left; Blender markers use
    origin bottom-left, so y is flipped. Marker frames are clip frames (1 = first frame of
    the clip), independent of the scene start frame. A track is split where the app lost
    the pin, so interpolated markers never slide across a gap.
    """
    fps = clip.fps if clip.fps > 0 else float(data.get("fps") or 30.0)
    last = clip.frame_duration
    width, height = clip.size
    dx = pattern_px / max(width, 1)
    dy = pattern_px / max(height, 1)
    tracks = clip.tracking.tracks
    created = 0
    max_gap = 4.0 / fps

    for tr in data["tracks"]:
        all_t, all_x, all_y = tr["t"], tr["x"], tr["y"]
        segs = _segments(all_t, max_gap)
        for si, (a, b) in enumerate(segs):
            ts, xs, ys = all_t[a:b], all_x[a:b], all_y[a:b]
            f0 = int(math.ceil(ts[0] * fps - 1e-6))
            f1 = int(math.floor(ts[-1] * fps + 1e-6))
            frames = [f for f in range(f0, f1 + 1) if 1 <= 1 + f + offset <= last]
            if len(frames) < min_length:
                continue
            name = "%s%03d" % (prefix, tr["id"]) + ("_%d" % si if len(segs) > 1 else "")
            track = tracks.new(name=name, frame=1 + frames[0] + offset)
            for f in frames:
                x, y = _interp(ts, xs, ys, f / fps)
                m = track.markers.insert_frame(1 + f + offset, co=(x, 1.0 - y))
                m.pattern_corners = ((-dx, -dy), (dx, -dy), (dx, dy), (-dx, dy))
                m.search_min = (-2.5 * dx, -2.5 * dy)
                m.search_max = (2.5 * dx, 2.5 * dy)
            track.select = False
            created += 1
    return created


def apply_camera_settings(clip, focal_mm, sensor_mm):
    cam = clip.tracking.camera
    if sensor_mm > 0:
        cam.sensor_width = sensor_mm
    if focal_mm > 0:
        cam.focal_length = focal_mm


def pick_keyframes(clip, key_gap):
    """Choose solver keyframes from the frame range covered by most tracks."""
    counts = {}
    for t in clip.tracking.tracks:
        for m in t.markers:
            if not m.mute:
                counts[m.frame] = counts.get(m.frame, 0) + 1
    if not counts:
        return None
    frames = sorted(counts)
    best = max(frames, key=lambda f: counts[f])
    a = best
    b = min(best + key_gap, frames[-1])
    if b - a < 3:
        a = max(frames[0], b - key_gap)
    return a, b


class CAMTRACK_OT_import(bpy.types.Operator, ImportHelper):
    bl_idname = "camtrack.import_json"
    bl_label = "Import CamTrack JSON"
    bl_options = {"REGISTER", "UNDO"}

    filename_ext = ".json"
    filter_glob: StringProperty(default="*.json", options={"HIDDEN"})

    offset: IntProperty(
        name="Frame offset",
        description="Shift imported markers by this many frames if the phone video and tracks are out of sync",
        default=0,
    )
    min_length: IntProperty(name="Min track length", default=10, min=2)
    prefix: StringProperty(name="Name prefix", default="CT_")
    focal_mm: FloatProperty(name="Focal length (mm)", description="0 keeps the current value", default=0.0, min=0.0)
    sensor_mm: FloatProperty(name="Sensor width (mm)", description="0 keeps the current value", default=0.0, min=0.0)
    solve: BoolProperty(name="Solve camera", description="Run camera solve after import", default=False)
    setup_scene: BoolProperty(name="Setup tracking scene", description="Create camera, constraints and background after a solve", default=False)
    key_gap: IntProperty(name="Keyframe gap", description="Frames between solver keyframes A and B", default=30, min=5)

    @classmethod
    def poll(cls, context):
        sd = context.space_data
        return sd is not None and sd.type == "CLIP_EDITOR" and sd.clip is not None

    def execute(self, context):
        clip = context.space_data.clip
        try:
            data = load_session(self.filepath)
        except (OSError, ValueError, KeyError) as e:
            self.report({"ERROR"}, "Cannot read file: %s" % e)
            return {"CANCELLED"}

        n = import_tracks(clip, data, self.offset, self.min_length, self.prefix)
        apply_camera_settings(clip, self.focal_mm, self.sensor_mm)
        msg = "Imported %d tracks" % n

        if self.solve and n >= 8:
            keys = pick_keyframes(clip, self.key_gap)
            if keys:
                clip.tracking.settings.keyframe_a, clip.tracking.settings.keyframe_b = keys
                try:
                    bpy.ops.clip.solve_camera()
                    msg += ", solved (error %.3f px)" % clip.tracking.reconstruction.average_error
                    if self.setup_scene:
                        bpy.ops.clip.setup_tracking_scene()
                except RuntimeError as e:
                    self.report({"WARNING"}, "Solve failed: %s" % e)
        elif self.solve:
            self.report({"WARNING"}, "Need at least 8 tracks to solve")

        self.report({"INFO"}, msg)
        return {"FINISHED"}


class CAMTRACK_PT_panel(bpy.types.Panel):
    bl_label = "CamTrack"
    bl_space_type = "CLIP_EDITOR"
    bl_region_type = "UI"
    bl_category = "CamTrack"

    def draw(self, context):
        col = self.layout.column()
        col.label(text="Tracks from the CamTrack app")
        col.operator(CAMTRACK_OT_import.bl_idname, icon="IMPORT")


classes = (CAMTRACK_OT_import, CAMTRACK_PT_panel)


def register():
    for c in classes:
        bpy.utils.register_class(c)


def unregister():
    for c in reversed(classes):
        bpy.utils.unregister_class(c)


if __name__ == "__main__":
    register()
