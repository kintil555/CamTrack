bl_info = {
    "name": "CamTrack Import",
    "author": "kintil555",
    "version": (1, 6, 0),
    "blender": (4, 2, 0),
    "location": "3D Viewport / Movie Clip Editor > Sidebar (N) > CamTrack",
    "description": "Import 2D tracks recorded by the CamTrack Android app as Blender motion tracking markers",
    "category": "Video Tools",
}

import bisect
import json
import math
import os
import shutil
import urllib.error
import urllib.parse
import urllib.request

import bpy
from mathutils import Matrix, Quaternion, Vector
from bpy.props import BoolProperty, FloatProperty, IntProperty, StringProperty
from bpy_extras.io_utils import ImportHelper


def load_session(path):
    with open(path, "r", encoding="utf-8") as f:
        data = json.load(f)
    if data.get("format") != "camtrack":
        raise ValueError("Not a CamTrack JSON file")
    return data


STD_FPS = (23.976, 24.0, 25.0, 29.97, 30.0, 48.0, 50.0, 59.94, 60.0)


def resolve_fps(clip, data, override=0.0):
    """Frame rate of the clip, used to map recorded seconds to clip frames.

    data["fps"] is the *analysis* rate of the phone (often 10-25), never the video rate, so it
    must not be used for this. Order: manual override, Blender's own clip.fps, then the rate
    implied by clip length / recorded duration snapped to a standard rate, then 30.
    """
    if override > 0:
        return float(override)
    if clip is None:
        r = bpy.context.scene.render
        return float(r.fps) / float(r.fps_base or 1.0)
    fps = float(getattr(clip, "fps", 0.0) or 0.0)
    if fps > 0:
        return fps
    dur = float(data.get("duration") or 0.0)
    n = int(clip.frame_duration)
    if dur > 0 and n > 1:
        est = (n - 1) / dur
        best = min(STD_FPS, key=lambda v: abs(v - est))
        return best if abs(best - est) / best < 0.06 else est
    return 30.0


def _interp(ts, xs, ys, t):
    """Cubic Hermite interpolation of (x, y) at time t. ts is sorted ascending.

    Tangents are finite differences over the neighbouring samples, so the path stays smooth
    when the phone analysed fewer frames than the video has (no linear corner cutting).
    """
    i = bisect.bisect_left(ts, t)
    if i <= 0:
        return xs[0], ys[0]
    if i >= len(ts):
        return xs[-1], ys[-1]
    t0, t1 = ts[i - 1], ts[i]
    h = t1 - t0
    if h <= 0:
        return xs[i], ys[i]
    s = (t - t0) / h

    def tangent(k):
        lo = max(k - 1, 0)
        hi = min(k + 1, len(ts) - 1)
        d = ts[hi] - ts[lo]
        if d <= 0:
            return 0.0, 0.0
        return (xs[hi] - xs[lo]) / d, (ys[hi] - ys[lo]) / d

    m0 = tangent(i - 1)
    m1 = tangent(i)
    s2 = s * s
    s3 = s2 * s
    h00 = 2 * s3 - 3 * s2 + 1
    h10 = s3 - 2 * s2 + s
    h01 = -2 * s3 + 3 * s2
    h11 = s3 - s2
    x = h00 * xs[i - 1] + h10 * h * m0[0] + h01 * xs[i] + h11 * h * m1[0]
    y = h00 * ys[i - 1] + h10 * h * m0[1] + h01 * ys[i] + h11 * h * m1[1]
    return x, y


def _segments(ts, max_gap):
    """Index ranges (a, b) of ts without a time gap larger than max_gap seconds."""
    out, a = [], 0
    for i in range(1, len(ts) + 1):
        if i == len(ts) or ts[i] - ts[i - 1] > max_gap:
            if i - a >= 2:
                out.append((a, i))
            a = i
    return out


def import_tracks(clip, data, offset=0, min_length=10, prefix="CT_", pattern_px=12.0, fps_override=0.0):
    """Create tracks with one marker per video frame. Returns the number of tracks created.

    JSON x/y are upright-normalized with origin top-left; Blender markers use
    origin bottom-left, so y is flipped. Marker frames are clip frames (1 = first frame of
    the clip), independent of the scene start frame. A track is split where the app lost
    the pin, so interpolated markers never slide across a gap.
    """
    fps = resolve_fps(clip, data, fps_override)
    src_fps = float(data.get("fps") or fps)
    last = clip.frame_duration
    width, height = clip.size
    dx = pattern_px / max(width, 1)
    dy = pattern_px / max(height, 1)
    tracks = clip.tracking.tracks
    created = 0
    max_gap = max(4.0 / fps, 3.5 / max(src_fps, 1.0))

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


def _slerp_at(ts, qs, t):
    i = bisect.bisect_right(ts, t)
    if i <= 0:
        return qs[0].copy()
    if i >= len(ts):
        return qs[-1].copy()
    span = ts[i] - ts[i - 1]
    if span <= 0:
        return qs[i - 1].copy()
    return qs[i - 1].slerp(qs[i], (t - ts[i - 1]) / span)


def _pose_at(ts, locs, qs, t):
    i = bisect.bisect_right(ts, t)
    if i <= 0:
        return locs[0].copy(), qs[0].copy()
    if i >= len(ts):
        return locs[-1].copy(), qs[-1].copy()
    span = ts[i] - ts[i - 1]
    if span <= 0:
        return locs[i - 1].copy(), qs[i - 1].copy()
    k = (t - ts[i - 1]) / span
    return locs[i - 1].lerp(locs[i], k), qs[i - 1].slerp(qs[i], k)


def import_pose_camera(context, clip, data, offset=0, fps_override=0.0):
    """Key a camera with the full ARCore pose (position + rotation), json version 3.

    ARCore world is y-up (gravity aligned) and its camera looks down -Z with +Y up, same as a
    Blender camera, so only the world needs turning 90 degrees about X to become z-up.
    """
    pose, cam = data.get("pose"), data.get("camera")
    if not pose or not cam or not pose.get("t"):
        return None
    fps = resolve_fps(clip, data, fps_override)
    ts, flat = pose["t"], pose["p"]
    rx = Matrix.Rotation(math.radians(90.0), 3, "X")
    rxq = rx.to_quaternion()
    locs, qs = [], []
    for i in range(len(ts)):
        tx, ty, tz, qx, qy, qz, qw = flat[7 * i:7 * i + 7]
        locs.append(rx @ Vector((tx, ty, tz)))
        q = rxq @ Quaternion((qw, qx, qy, qz))
        if qs and qs[-1].dot(q) < 0:
            q.negate()
        qs.append(q)

    cd = bpy.data.cameras.new("CamTrack")
    cd.sensor_fit = "HORIZONTAL"
    cd.sensor_width = 36.0
    hfov = float(cam.get("hfov") or 0.0)
    if hfov > 0.01:
        cd.lens = 18.0 / math.tan(hfov / 2.0)
    obj = bpy.data.objects.new("CamTrack_Camera", cd)
    context.scene.collection.objects.link(obj)
    context.scene.camera = obj
    obj.rotation_mode = "QUATERNION"
    f0 = int(math.ceil(ts[0] * fps - 1e-6))
    f1 = int(math.floor(ts[-1] * fps + 1e-6))
    for f in range(f0, f1 + 1):
        loc, q = _pose_at(ts, locs, qs, f / fps)
        obj.location = loc
        obj.rotation_quaternion = q
        fr = 1 + f + offset
        obj.keyframe_insert("location", frame=fr)
        obj.keyframe_insert("rotation_quaternion", frame=fr)
    return obj


def import_camera(context, clip, data, offset=0, fps_override=0.0):
    """Keyframe a camera with the phone's real orientation (gyro fusion, v2 files only).

    JSON q = world<-camera in image axes (x right, y down, z forward), world z-up.
    Blender cameras look down -Z with +Y up, so the camera frame is flipped on y and z.
    """
    rot, cam = data.get("rotation"), data.get("camera")
    if not rot or not cam or not rot.get("t"):
        return None
    fps = resolve_fps(clip, data, fps_override)
    ts, flat = rot["t"], rot["q"]
    flip = Matrix.Diagonal((1.0, -1.0, -1.0))
    qs = []
    for i in range(len(ts)):
        q = Quaternion(flat[4 * i:4 * i + 4])
        qb = (q.to_matrix() @ flip).to_quaternion()
        if qs and qs[-1].dot(qb) < 0:
            qb.negate()
        qs.append(qb)

    cd = bpy.data.cameras.new("CamTrack")
    cd.sensor_fit = "AUTO"
    cd.sensor_width = cam["sensor_long_mm"]
    cd.lens = cam["focal_mm"]
    obj = bpy.data.objects.new("CamTrack_Camera", cd)
    context.scene.collection.objects.link(obj)
    context.scene.camera = obj
    obj.rotation_mode = "QUATERNION"
    f0 = int(math.ceil(ts[0] * fps - 1e-6))
    f1 = int(math.floor(ts[-1] * fps + 1e-6))
    for f in range(f0, f1 + 1):
        obj.rotation_quaternion = _slerp_at(ts, qs, f / fps)
        obj.keyframe_insert("rotation_quaternion", frame=1 + f + offset)
    return obj


def apply_camera_settings(clip, focal_mm, sensor_mm):
    cam = clip.tracking.camera
    if sensor_mm > 0:
        cam.sensor_width = sensor_mm
    if focal_mm > 0:
        cam.focal_length = focal_mm


def refine_intrinsics(clip):
    """Let the solver fit focal length (phone zoom/crop is rarely known exactly)."""
    st = clip.tracking.settings
    for name in ("refine_intrinsics_focal_length", "use_keyframe_selection"):
        if hasattr(st, name):
            try:
                setattr(st, name, True)
            except (AttributeError, TypeError):
                pass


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


def find_video(json_path, data):
    """The .mp4 beside the JSON: same base name first, then the name stored in the file."""
    folder = os.path.dirname(json_path)
    stem = os.path.splitext(os.path.basename(json_path))[0]
    for name in (stem + ".mp4", os.path.basename(data.get("video") or "")):
        path = os.path.join(folder, name)
        if name and os.path.isfile(path):
            return path
    return None


def match_scene(scene, clip):
    """Scene FPS and resolution follow the footage, so camera keys and video stay in sync."""
    fps = float(clip.fps or 30.0)
    scene.render.fps = max(1, round(fps))
    scene.render.fps_base = scene.render.fps / fps
    w, h = clip.size
    if w and h:
        scene.render.resolution_x, scene.render.resolution_y = w, h


def setup_vfx(scene, cam, clip, offset=0):
    """Footage as viewport background and as the compositor's layer under the render."""
    clip.frame_start = 1 + offset
    cam.data.show_background_images = True
    bg = cam.data.background_images.new()
    bg.source = "MOVIE_CLIP"
    bg.clip = clip
    bg.alpha = 1.0
    scene.render.film_transparent = True

    new_api = hasattr(scene, "compositing_node_group")  # Blender 5.0+
    if new_api:
        tree = bpy.data.node_groups.new("CamTrack VFX", "CompositorNodeTree")
        tree.interface.new_socket(name="Image", in_out="OUTPUT", socket_type="NodeSocketColor")
        out = tree.nodes.new("NodeGroupOutput")
        scene.compositing_node_group = tree
    else:
        scene.use_nodes = True
        tree = scene.node_tree
        tree.nodes.clear()
        out = tree.nodes.new("CompositorNodeComposite")
    footage = tree.nodes.new("CompositorNodeMovieClip")
    footage.clip = clip
    render = tree.nodes.new("CompositorNodeRLayers")
    over = tree.nodes.new("CompositorNodeAlphaOver")
    images = [s for s in over.inputs if s.type == "RGBA"]
    tree.links.new(footage.outputs["Image"], images[0])
    tree.links.new(render.outputs["Image"], images[1])
    tree.links.new(over.outputs["Image"], out.inputs[0])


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
    import_rotation: BoolProperty(name="Import phone camera rotation", description="Key a camera with the gyro orientation recorded by the app", default=True)
    solve: BoolProperty(name="Solve camera", description="Run camera solve after import", default=False)
    setup_scene: BoolProperty(name="Setup tracking scene", description="Create camera, constraints and background after a solve", default=False)
    fps_override: FloatProperty(
        name="Clip FPS",
        description="0 = detect automatically. Set it if the markers drift against the video over time",
        default=0.0,
        min=0.0,
    )
    use_video: BoolProperty(name="Video for VFX", description="Load the .mp4 beside the JSON, match FPS/resolution and composite the render over it", default=True)
    refine_focal: BoolProperty(name="Refine focal length", description="Let the solver adjust focal length", default=True)
    key_gap: IntProperty(name="Keyframe gap", description="Frames between solver keyframes A and B", default=30, min=5)

    def execute(self, context):
        clip = _get_clip(context)
        try:
            data = load_session(self.filepath)
        except (OSError, ValueError, KeyError) as e:
            self.report({"ERROR"}, "Cannot read file: %s" % e)
            return {"CANCELLED"}

        msg = ""
        n = 0
        video = None
        if self.use_video:
            path = find_video(self.filepath, data)
            if path:
                video = bpy.data.movieclips.load(path, check_existing=True)
                match_scene(context.scene, video)
            else:
                self.report({"WARNING"}, "No .mp4 beside the JSON; camera only")
        # Keys must follow the footage rate, even from the 3D Viewport.
        fps_clip = clip or video
        if clip is not None:
            n = import_tracks(clip, data, self.offset, self.min_length, self.prefix, fps_override=self.fps_override)
            apply_camera_settings(clip, self.focal_mm, self.sensor_mm)
            if self.refine_focal:
                refine_intrinsics(clip)
            msg = "Imported %d tracks @ %.3f fps" % (n, resolve_fps(clip, data, self.fps_override))
        if self.import_rotation or clip is None:
            cam = import_pose_camera(context, fps_clip, data, self.offset, self.fps_override)
            kind = "position+rotation keyed (ARCore)"
            if not cam:
                cam = import_camera(context, fps_clip, data, self.offset, self.fps_override)
                kind = "rotation keyed"
            if cam:
                msg += ("; " if msg else "") + "camera " + kind
                _fit_timeline(context, cam)
                if video:
                    setup_vfx(context.scene, cam, video, self.offset)
                    msg += "; video synced for VFX"
            elif clip is None:
                self.report({"WARNING"}, "No camera data in this file (needs a recording from a newer app)")
                return {"CANCELLED"}

        if self.solve and clip is not None and n >= 8:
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
            self.report({"WARNING"}, "Solve needs a clip with at least 8 tracks (use the Movie Clip Editor)")

        self.report({"INFO"}, msg)
        return {"FINISHED"}


def _fit_timeline(context, cam):
    """Make the scene range cover the keyed camera so it plays right away."""
    ad = cam.animation_data
    if ad is None or ad.action is None:
        return
    a, b = ad.action.frame_range
    context.scene.frame_start = int(a)
    context.scene.frame_end = max(int(b), int(a) + 1)
    context.scene.frame_set(context.scene.frame_start)


def _get_clip(context):
    """The clip open in the Movie Clip Editor, or None (3D Viewport, or no clip loaded)."""
    sd = context.space_data
    if sd is not None and sd.type == "CLIP_EDITOR":
        return sd.clip
    return None


def _normalize_base(url):
    """Accepts 192.168.1.5:8080/token, http://.../token/ and returns a base url ending in '/'."""
    url = url.strip()
    if not url:
        raise ValueError("Enter the address shown in the app (Share > Share over Wi-Fi)")
    if "://" not in url:
        url = "http://" + url
    return url if url.endswith("/") else url + "/"


def _download(url, dest):
    with urllib.request.urlopen(url, timeout=30) as r, open(dest, "wb") as f:
        shutil.copyfileobj(r, f)


class CAMTRACK_OT_fetch_phone(bpy.types.Operator):
    bl_idname = "camtrack.fetch_phone"
    bl_label = "Fetch from phone (Wi-Fi)"
    bl_description = "Download a recording from the CamTrack app over the local network, then open the import dialog"

    index: IntProperty(name="Recording", description="0 = newest recording on the phone", default=0, min=0)
    download_video: BoolProperty(name="Download video", description="Also download the .mp4 (VFX compositing and 2D tracks)", default=True)
    folder: StringProperty(
        name="Save to",
        description="Folder for the downloaded files",
        default=os.path.join("~", "CamTrack"),
        subtype="DIR_PATH",
    )

    def invoke(self, context, event):
        return context.window_manager.invoke_props_dialog(self)

    def execute(self, context):
        try:
            base = _normalize_base(context.window_manager.camtrack_url)
            with urllib.request.urlopen(base + "api/list", timeout=10) as r:
                listing = json.loads(r.read().decode("utf-8"))
            files = listing.get("files", [])
            if listing.get("app") != "camtrack" or not files:
                self.report({"ERROR"}, "No recordings on the phone")
                return {"CANCELLED"}
            item = files[min(self.index, len(files) - 1)]
            folder = os.path.abspath(os.path.expanduser(bpy.path.abspath(self.folder)))
            os.makedirs(folder, exist_ok=True)
            json_path = os.path.join(folder, item["name"] + ".json")
            _download(urllib.parse.urljoin(base, item["json"]), json_path)
            video_path = None
            if self.download_video and item.get("video"):
                video_path = os.path.join(folder, item["name"] + ".mp4")
                _download(urllib.parse.urljoin(base, item["video"]), video_path)
        except (OSError, ValueError, KeyError) as e:
            self.report({"ERROR"}, "Fetch failed: %s" % e)
            return {"CANCELLED"}

        sd = context.space_data
        if video_path and sd is not None and sd.type == "CLIP_EDITOR" and sd.clip is None:
            bpy.ops.clip.open(directory=folder + os.sep, files=[{"name": os.path.basename(video_path)}])
        bpy.ops.camtrack.import_json("INVOKE_DEFAULT", filepath=json_path)
        return {"FINISHED"}


class CAMTRACK_PT_panel(bpy.types.Panel):
    """Sidebar (N) panel in the Movie Clip Editor."""
    bl_label = "CamTrack"
    bl_space_type = "CLIP_EDITOR"
    bl_region_type = "UI"
    bl_category = "CamTrack"

    def draw(self, context):
        col = self.layout.column()
        col.label(text="Tracks from the CamTrack app")
        col.operator(CAMTRACK_OT_import.bl_idname, icon="IMPORT")
        col.separator()
        col.label(text="Over Wi-Fi (phone and PC on one network)")
        col.prop(context.window_manager, "camtrack_url", text="Phone address")
        col.operator(CAMTRACK_OT_fetch_phone.bl_idname, icon="URL")


class CAMTRACK_PT_panel_view3d(CAMTRACK_PT_panel):
    """Sidebar (N) panel in the 3D Viewport: no video or clip needed, imports the camera."""
    bl_space_type = "VIEW_3D"

    def draw(self, context):
        col = self.layout.column()
        col.label(text="Camera from the CamTrack app")
        col.operator(CAMTRACK_OT_import.bl_idname, icon="IMPORT")
        col.separator()
        col.label(text="Over Wi-Fi (phone and PC on one network)")
        col.prop(context.window_manager, "camtrack_url", text="Phone address")
        col.operator(CAMTRACK_OT_fetch_phone.bl_idname, icon="URL")


classes = (CAMTRACK_OT_import, CAMTRACK_OT_fetch_phone, CAMTRACK_PT_panel, CAMTRACK_PT_panel_view3d)


def register():
    bpy.types.WindowManager.camtrack_url = StringProperty(
        name="Phone address",
        description="Address from the app: Share > Share over Wi-Fi (e.g. http://192.168.1.5:8080/abc123/)",
        default="",
    )
    for c in classes:
        bpy.utils.register_class(c)


def unregister():
    for c in reversed(classes):
        bpy.utils.unregister_class(c)
    del bpy.types.WindowManager.camtrack_url


if __name__ == "__main__":
    register()
