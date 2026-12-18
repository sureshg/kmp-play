package ffm

import dev.suresh.ffm.*
import java.lang.foreign.*
import java.lang.foreign.MemorySegment.NULL
import java.lang.foreign.ValueLayout.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import kotlin.io.path.Path
import kotlin.io.path.fileSize
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTimedValue

/** Main display ID, logical (point) dimensions and backing [scale] (2.0 on Retina). */
value class Display(val id: Int, val width: Long, val height: Long, val scale: Double)

/** Point in display coordinates. */
value class Point(val x: Double, val y: Double)

/** Screen-space rectangle in display coordinates. */
value class Rect(val x: Double, val y: Double, val width: Double, val height: Double)

/** Interactive UI control discovered via the macOS Accessibility tree. */
value class AxControl(val role: String, val title: String, val bounds: Rect)

/**
 * Pure Kotlin FFM bridge to macOS desktop APIs (CoreGraphics, ApplicationServices, CoreFoundation,
 * ImageIO).
 *
 * Requires Accessibility, Screen Recording and Microphone permissions for the host terminal/IDE.
 */
object MacDesktop {

  private const val UTF8 = 0x08000100
  private const val HID_TAP = 0
  private const val COMBINED_STATE = 0
  private const val MOUSE_DOWN = 1
  private const val MOUSE_UP = 2
  private const val MOUSE_MOVED = 5
  private const val BTN_LEFT = 0
  private const val CLICK_STATE_FIELD = 1
  private const val SCROLL_PIXEL = 0
  private const val AX_TYPE_CGPOINT = 1
  private const val AX_TYPE_CGSIZE = 2
  private const val AX_MAX_DEPTH = 8
  private const val AX_MAX_CHILDREN = 64L
  private const val MAX_UNICODE_CHARS = 20

  private val INTERACTIVE_ROLES: Set<String> =
      ["AXButton", "AXLink", "AXMenuItem", "AXCheckBox", "AXRadioButton", "AXTab"]

  init {
    for (fw in ["CoreGraphics", "CoreFoundation", "ApplicationServices", "ImageIO"]) {
      System.load("/System/Library/Frameworks/$fw.framework/$fw")
    }
  }

  private val CG_POINT =
      MemoryLayout.structLayout(JAVA_DOUBLE.withName("x"), JAVA_DOUBLE.withName("y"))
  private val CF_RANGE =
      MemoryLayout.structLayout(C_LONG.withName("location"), C_LONG.withName("length"))

  private val cgMainDisplayID = downcallHandle("CGMainDisplayID", FunctionDescriptor.of(C_INT))
  private val cgDisplayWide =
      downcallHandle("CGDisplayPixelsWide", FunctionDescriptor.of(C_LONG, C_INT))
  private val cgDisplayHigh =
      downcallHandle("CGDisplayPixelsHigh", FunctionDescriptor.of(C_LONG, C_INT))
  private val cgDisplayCopyMode =
      downcallHandle("CGDisplayCopyDisplayMode", FunctionDescriptor.of(C_POINTER, C_INT))
  private val cgModePixelWidth =
      downcallHandle("CGDisplayModeGetPixelWidth", FunctionDescriptor.of(C_LONG, C_POINTER))
  private val cgPreflightScreen =
      downcallHandle("CGPreflightScreenCaptureAccess", FunctionDescriptor.of(JAVA_BOOLEAN))
  private val cgDisplayImage =
      downcallHandle("CGDisplayCreateImage", FunctionDescriptor.of(C_POINTER, C_INT))
  private val cgEventCreate =
      downcallHandle("CGEventCreate", FunctionDescriptor.of(C_POINTER, C_POINTER))
  private val cgEventLocation =
      downcallHandle("CGEventGetLocation", FunctionDescriptor.of(CG_POINT, C_POINTER))
  private val cgMouseEvent =
      downcallHandle(
          "CGEventCreateMouseEvent",
          FunctionDescriptor.of(C_POINTER, C_POINTER, C_INT, CG_POINT, C_INT),
      )
  private val cgScrollEvent =
      downcallHandle(
          "CGEventCreateScrollWheelEvent2",
          FunctionDescriptor.of(C_POINTER, C_POINTER, C_INT, C_INT, C_INT, C_INT, C_INT),
      )
  private val cgKeyEvent =
      downcallHandle(
          "CGEventCreateKeyboardEvent",
          FunctionDescriptor.of(C_POINTER, C_POINTER, JAVA_SHORT, JAVA_BOOLEAN),
      )
  private val cgSetUnicode =
      downcallHandle(
          "CGEventKeyboardSetUnicodeString",
          FunctionDescriptor.ofVoid(C_POINTER, C_LONG, C_POINTER),
      )
  private val cgSetFlags =
      downcallHandle("CGEventSetFlags", FunctionDescriptor.ofVoid(C_POINTER, C_LONG))
  private val cgSetIntField =
      downcallHandle(
          "CGEventSetIntegerValueField",
          FunctionDescriptor.ofVoid(C_POINTER, C_INT, C_LONG),
      )
  private val cgEventPost =
      downcallHandle("CGEventPost", FunctionDescriptor.ofVoid(C_INT, C_POINTER))
  private val cgKeyState =
      downcallHandle(
          "CGEventSourceKeyState",
          FunctionDescriptor.of(JAVA_BOOLEAN, C_INT, JAVA_SHORT),
      )

  private val axIsTrusted =
      downcallHandle("AXIsProcessTrusted", FunctionDescriptor.of(JAVA_BOOLEAN))
  private val axSystemWide =
      downcallHandle("AXUIElementCreateSystemWide", FunctionDescriptor.of(C_POINTER))
  private val axCopyAttr =
      downcallHandle(
          "AXUIElementCopyAttributeValue",
          FunctionDescriptor.of(C_INT, C_POINTER, C_POINTER, C_POINTER),
      )
  private val axValueGet =
      downcallHandle(
          "AXValueGetValue",
          FunctionDescriptor.of(JAVA_BOOLEAN, C_POINTER, C_INT, C_POINTER),
      )

  private val cfStrCreate =
      downcallHandle(
          "CFStringCreateWithCString",
          FunctionDescriptor.of(C_POINTER, C_POINTER, C_POINTER, C_INT),
      )
  private val cfStrLength =
      downcallHandle("CFStringGetLength", FunctionDescriptor.of(C_LONG, C_POINTER))
  private val cfStrGetChars =
      downcallHandle(
          "CFStringGetCharacters",
          FunctionDescriptor.ofVoid(C_POINTER, CF_RANGE, C_POINTER),
      )
  private val cfUrlFromPath =
      downcallHandle(
          "CFURLCreateFromFileSystemRepresentation",
          FunctionDescriptor.of(C_POINTER, C_POINTER, C_POINTER, C_LONG, JAVA_BOOLEAN),
      )
  private val cfArrayCount =
      downcallHandle("CFArrayGetCount", FunctionDescriptor.of(C_LONG, C_POINTER))
  private val cfArrayAt =
      downcallHandle("CFArrayGetValueAtIndex", FunctionDescriptor.of(C_POINTER, C_POINTER, C_LONG))
  private val cfRelease = downcallHandle("CFRelease", FunctionDescriptor.ofVoid(C_POINTER))

  private val cgImgDestCreate =
      downcallHandle(
          "CGImageDestinationCreateWithURL",
          FunctionDescriptor.of(C_POINTER, C_POINTER, C_POINTER, C_LONG, C_POINTER),
      )
  private val cgImgDestAdd =
      downcallHandle(
          "CGImageDestinationAddImage",
          FunctionDescriptor.ofVoid(C_POINTER, C_POINTER, C_POINTER),
      )
  private val cgImgDestFinalize =
      downcallHandle("CGImageDestinationFinalize", FunctionDescriptor.of(JAVA_BOOLEAN, C_POINTER))

  private val AX_ROLE = cfConstant("AXRole")
  private val AX_TITLE = cfConstant("AXTitle")
  private val AX_CHILDREN = cfConstant("AXChildren")
  private val AX_POSITION = cfConstant("AXPosition")
  private val AX_SIZE = cfConstant("AXSize")
  private val AX_FOCUSED_APP = cfConstant("AXFocusedApplication")
  private val AX_FOCUSED_WINDOW = cfConstant("AXFocusedWindow")

  /** `true` if macOS Accessibility permission is granted. */
  val hasAccessibility: Boolean
    get() = axIsTrusted.invokeExact() as Boolean

  /** `true` if macOS Screen Recording permission is granted. */
  val hasScreenAccess: Boolean
    get() = cgPreflightScreen.invokeExact() as Boolean

  /** Primary display ID, point dimensions and backing scale. */
  fun display(): Display =
      Arena.ofConfined().use { arena ->
        val id = cgMainDisplayID.invokeExact() as Int
        val width = cgDisplayWide.invokeExact(id) as Long
        val mode = arena.own(cgDisplayCopyMode.invokeExact(id) as MemorySegment)
        val pixelWidth = if (mode == NULL) width else cgModePixelWidth.invokeExact(mode) as Long
        Display(id, width, cgDisplayHigh.invokeExact(id) as Long, pixelWidth.toDouble() / width)
      }

  /** Captures the main display to [filePath] as [uti] (e.g. `public.png`) via ImageIO. */
  fun captureScreen(filePath: String, uti: String = "public.jpeg"): Boolean =
      hasScreenAccess &&
          Arena.ofConfined().use { arena ->
            val path = arena.allocateFrom(filePath)
            val url =
                arena.own(
                    cfUrlFromPath.invokeExact(NULL, path, path.byteSize() - 1, false)
                        as MemorySegment,
                )
            val img = arena.own(cgDisplayImage.invokeExact(display().id) as MemorySegment)
            val dest =
                arena.own(
                    cgImgDestCreate.invokeExact(url, arena.cfString(uti), 1L, NULL)
                        as MemorySegment,
                )
            when (NULL) {
              img,
              dest -> false
              else -> {
                cgImgDestAdd.invoke(dest, img, NULL)
                cgImgDestFinalize.invokeExact(dest) as Boolean
              }
            }
          }

  /** Records 16 kHz mono 16-bit PCM audio normalized to `[-1.0, 1.0]`. */
  fun recordAudio(duration: Duration): FloatArray {
    val format = AudioFormat(16_000f, 16, 1, true, false)
    val bytes =
        AudioSystem.getTargetDataLine(format).use { line ->
          line.open(format)
          line.start()
          AudioInputStream(line).readNBytes(32 * duration.inWholeMilliseconds.toInt())
        }
    val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return FloatArray(samples.remaining()) { samples[it] / 32768f }
  }

  /** Current mouse cursor location in display coordinates. */
  fun mouseLocation(): Point =
      Arena.ofConfined().use { arena ->
        val ev = arena.event(cgEventCreate.invokeExact(NULL) as MemorySegment)
        val [x, y] = (cgEventLocation.invoke(arena, ev) as MemorySegment).toArray(JAVA_DOUBLE)
        Point(x, y)
      }

  /** Moves the mouse cursor to display coordinates `(x, y)`. */
  fun moveMouse(x: Double, y: Double) = postMouse(MOUSE_MOVED, x, y)

  /** Sends a left mouse click (multi-click when [clicks] > 1) at `(x, y)`. */
  fun click(x: Double, y: Double, clicks: Int = 1) {
    for (n in 1..clicks) {
      postMouse(MOUSE_DOWN, x, y, n)
      Thread.sleep(20)
      postMouse(MOUSE_UP, x, y, n)
    }
  }

  /** Pixel-based scroll (`dy > 0` scrolls up). */
  fun scroll(dx: Int, dy: Int) =
      Arena.ofConfined().use { arena ->
        post(
            arena.event(
                cgScrollEvent.invokeExact(NULL, SCROLL_PIXEL, 2, dy, dx, 0) as MemorySegment,
            ),
        )
      }

  /** Types arbitrary Unicode [text] into the focused app, never splitting a surrogate pair. */
  fun typeText(text: String) =
      Arena.ofConfined().use { arena ->
        val chars = arena.allocateFrom(JAVA_CHAR, *text.toCharArray())
        var start = 0
        while (start < text.length) {
          var end = minOf(start + MAX_UNICODE_CHARS, text.length)
          if (end < text.length && text[end - 1].isHighSurrogate()) end--
          for (down in [true, false]) {
            val ev = arena.keyEvent(0, down)
            cgSetUnicode.invoke(ev, (end - start).toLong(), chars.asSlice(start * 2L))
            post(ev)
          }
          start = end
        }
      }

  /** Presses a virtual [keyCode] (e.g. 36 = Return) with optional `CGEventFlags` [modifiers]. */
  fun pressKey(keyCode: Short, modifiers: Long = 0) =
      Arena.ofConfined().use { arena ->
        for (down in [true, false]) {
          val ev = arena.keyEvent(keyCode, down)
          if (modifiers != 0L) cgSetFlags.invoke(ev, modifiers)
          post(ev)
          if (down) Thread.sleep(15)
        }
      }

  /** Blocks until the physical [keyCode] is released or [timeout] elapses. */
  fun waitForKeyRelease(keyCode: Short, timeout: Duration) {
    val deadline = TimeSource.Monotonic.markNow() + timeout
    while (
        cgKeyState.invokeExact(COMBINED_STATE, keyCode) as Boolean && deadline.hasNotPassedNow()
    ) {
      Thread.sleep(10)
    }
  }

  /** Title of the currently focused application. */
  fun frontmostApp(): String =
      when (hasAccessibility) {
        false -> "<denied>"
        true ->
            Arena.ofConfined().use { it.axString(it.focusedApp(), AX_TITLE).ifEmpty { "<none>" } }
      }

  /** Up to [limit] interactive controls from the focused window's Accessibility tree. */
  fun axControls(limit: Int = 12): List<AxControl> =
      when (hasAccessibility) {
        false -> []
        true ->
            Arena.ofConfined().use { arena ->
              val window = arena.axAttr(arena.focusedApp(), AX_FOCUSED_WINDOW)
              buildList { walkAx(window, this, limit, 0) }
            }
      }

  private fun postMouse(type: Int, x: Double, y: Double, clicks: Int = 0) =
      Arena.ofConfined().use { arena ->
        val point = arena.allocateFrom(JAVA_DOUBLE, x, y)
        val ev = arena.event(cgMouseEvent.invokeExact(NULL, type, point, BTN_LEFT) as MemorySegment)
        if (clicks > 0) cgSetIntField.invoke(ev, CLICK_STATE_FIELD, clicks.toLong())
        post(ev)
      }

  private fun post(event: MemorySegment) {
    cgEventPost.invoke(HID_TAP, event)
  }

  /** Process-lifetime CFString key (intentionally never released). */
  private fun cfConstant(value: String): MemorySegment =
      cfStrCreate.invokeExact(NULL, Arena.global().allocateFrom(value), UTF8) as MemorySegment

  /** Ties a CoreFoundation `Create`/`Copy` ref to this arena: `CFRelease` runs when it closes. */
  private fun Arena.own(ref: MemorySegment): MemorySegment =
      if (ref == NULL) NULL else ref.reinterpret(this) { cfRelease.invoke(it) }

  /** Like [own], but fails fast instead of passing a NULL event to CoreGraphics (native crash). */
  private fun Arena.event(ref: MemorySegment): MemorySegment {
    check(ref != NULL) { "CGEvent creation failed (no window server?)" }
    return own(ref)
  }

  private fun Arena.cfString(value: String): MemorySegment =
      own(cfStrCreate.invokeExact(NULL, allocateFrom(value), UTF8) as MemorySegment)

  private fun Arena.keyEvent(keyCode: Short, down: Boolean): MemorySegment =
      event(cgKeyEvent.invokeExact(NULL, keyCode, down) as MemorySegment)

  private fun Arena.focusedApp(): MemorySegment =
      axAttr(own(axSystemWide.invokeExact() as MemorySegment), AX_FOCUSED_APP)

  private fun Arena.axAttr(elem: MemorySegment, key: MemorySegment): MemorySegment {
    val out = allocate(C_POINTER)
    val found = elem != NULL && axCopyAttr.invokeExact(elem, key, out) as Int == 0
    return if (found) own(out[C_POINTER, 0]) else NULL
  }

  private fun Arena.axString(elem: MemorySegment, key: MemorySegment): String {
    val ref = axAttr(elem, key)
    val len = if (ref == NULL) 0L else cfStrLength.invokeExact(ref) as Long
    val chars = allocate(JAVA_CHAR, len)
    if (len > 0) cfStrGetChars.invoke(ref, allocateFrom(C_LONG, 0L, len), chars)
    return String(chars.toArray(JAVA_CHAR))
  }

  private fun Arena.axValue(
      elem: MemorySegment,
      key: MemorySegment,
      type: Int,
      out: MemorySegment,
  ): Boolean {
    val ref = axAttr(elem, key)
    return ref != NULL && axValueGet.invokeExact(ref, type, out) as Boolean
  }

  /** Visible (≥ 3pt) bounds from the `AXPosition` + `AXSize` attributes. */
  private fun Arena.axBounds(elem: MemorySegment): Rect? {
    val point = allocate(JAVA_DOUBLE, 2)
    val size = allocate(JAVA_DOUBLE, 2)
    val found =
        axValue(elem, AX_POSITION, AX_TYPE_CGPOINT, point) &&
            axValue(elem, AX_SIZE, AX_TYPE_CGSIZE, size)
    val [x, y] = point.toArray(JAVA_DOUBLE)
    val [width, height] = size.toArray(JAVA_DOUBLE)
    return if (found && width >= 3 && height >= 3) Rect(x, y, width, height) else null
  }

  /**
   * Depth-first walk; one arena per node so peak native memory is bounded by depth, not tree size.
   */
  private fun walkAx(elem: MemorySegment, out: MutableList<AxControl>, limit: Int, depth: Int) {
    if (out.size < limit && depth <= AX_MAX_DEPTH)
        Arena.ofConfined().use { arena ->
          val role = arena.axString(elem, AX_ROLE)
          val title = arena.axString(elem, AX_TITLE)
          val bounds =
              if (role in INTERACTIVE_ROLES && title.isNotEmpty()) arena.axBounds(elem) else null
          if (bounds != null) out += AxControl(role, title, bounds)

          val kids = arena.axAttr(elem, AX_CHILDREN)
          val count =
              if (kids == NULL) 0L
              else minOf(cfArrayCount.invokeExact(kids) as Long, AX_MAX_CHILDREN)
          for (i in 0..<count) walkAx(
              cfArrayAt.invokeExact(kids, i) as MemorySegment,
              out,
              limit,
              depth + 1,
          )
        }
  }
}

/** Manual smoke test for mouse, screenshot and audio. Run from the IDE gutter on macOS. */
fun main() {
  val display = MacDesktop.display()
  println(
      "Display ${display.width}x${display.height} @${display.scale}x | " +
          "Accessibility=${MacDesktop.hasAccessibility} | ScreenRecording=${MacDesktop.hasScreenAccess}",
  )
  testMouse(display)
  testScreenshot(display)
  testAudio()
}

private fun testMouse(display: Display) =
    when (MacDesktop.hasAccessibility) {
      false -> println("Mouse: SKIPPED (grant Accessibility to your IDE/terminal)")
      true -> {
        val original = MacDesktop.mouseLocation()
        val target = Point(display.width / 2.0, display.height / 2.0)
        MacDesktop.moveMouse(target.x, target.y)
        Thread.sleep(100)
        val actual = MacDesktop.mouseLocation()
        MacDesktop.moveMouse(original.x, original.y)
        val ok = abs(actual.x - target.x) < 1 && abs(actual.y - target.y) < 1
        println(
            "Mouse: ${if (ok) "OK" else "FAILED"} (expected $target, got $actual, restored to $original)",
        )
      }
    }

private fun testScreenshot(display: Display) {
  val file = Path(System.getProperty("java.io.tmpdir"), "mac-desktop.png")
  val (value, duration) =
      measureTimedValue { MacDesktop.captureScreen(file.toString(), "public.png") }
  val expected =
      "${(display.width * display.scale).toInt()}x${(display.height * display.scale).toInt()}"
  when (val image = if (value) ImageIO.read(file.toFile()) else null) {
    null -> println("Screenshot: FAILED (grant Screen Recording to your IDE/terminal)")
    else ->
        println(
            "Screenshot: OK ${image.width}x${image.height} (expected $expected), " +
                "${file.fileSize() / 1024} KB in $duration -> $file",
        )
  }
}

private fun testAudio() {
  println("Audio: recording 2s, say something...")
  val pcm = MacDesktop.recordAudio(2.seconds)
  val rms = sqrt(pcm.sumOf { it * it.toDouble() } / pcm.size)
  val peak = pcm.maxOf { abs(it) }
  val status = if (peak > 0.01f) "OK" else "SILENT (grant Microphone to your IDE/terminal)"
  println("Audio: $status (${pcm.size} samples, rms=%.4f, peak=%.4f)".format(rms, peak))
}
