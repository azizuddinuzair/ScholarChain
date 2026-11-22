package scholarchain.rag.runtime.plan

import scholarchain.core.model.NamedWindow

/** How a requested time range maps to a configured graph window. */
enum WindowChoice:
  /** A configured window, and how it was chosen. */
  case Window(windowId: String, rule: String)

  /** The range is not a configured window: no metric may be retrieved for it. */
  case NotMaterialized(requested: String)

/** Maps a requested time range to a configured window (deterministic; never the LLM):
  *   - an exact configured window ID;
  *   - `yearFrom` and `yearTo` equal to a configured window's start and end years;
  *   - "since YEAR" (`yearFrom` only): the configured dated window that starts at YEAR;
  *   - nothing at all: the all-years window;
  *   - anything else: NotMaterialized (the answer lists the available windows).
  */
final class WindowResolver(windows: Vector[NamedWindow], allYearsWindowId: String):
  require(windows.exists(_.windowId == allYearsWindowId), "the all-years window must be configured")

  def windowIds: Vector[String] = windows.map(_.windowId)

  /** `id (start-end)` of every configured window, for answers that list them. */
  def describe: Vector[String] =
    windows.map(w => s"${w.windowId} (${w.window.startYear}-${w.window.endYear})")

  /** The configured start and end year of every window (from configuration), by window ID. */
  def yearRanges: Map[String, (Int, Int)] =
    windows.map(w => w.windowId -> (w.window.startYear, w.window.endYear)).toMap

  def isConfigured(windowId: String): Boolean = windows.exists(_.windowId == windowId)

  def resolve(
      windowId: Option[String],
      yearFrom: Option[Int],
      yearTo: Option[Int]
  ): WindowChoice =
    (windowId, yearFrom, yearTo) match
      case (Some(w), None, None) =>
        if isConfigured(w) then WindowChoice.Window(w, "exact window ID")
        else WindowChoice.NotMaterialized(s"window $w")
      case (Some(w), _, _) =>
        // A window ID and a year range together must agree exactly.
        windows.find(_.windowId == w) match
          case Some(nw)
              if yearFrom.forall(_ == nw.window.startYear) &&
                yearTo.forall(_ == nw.window.endYear) =>
            WindowChoice.Window(w, "exact window ID")
          case _ => WindowChoice.NotMaterialized(s"window $w with years ${range(yearFrom, yearTo)}")
      case (None, Some(from), Some(to)) =>
        windows.find(w => w.window.startYear == from && w.window.endYear == to) match
          case Some(w) => WindowChoice.Window(w.windowId, "exact year range")
          case None    => WindowChoice.NotMaterialized(s"years $from-$to")
      case (None, Some(from), None) =>
        windows
          .filterNot(_.windowId == allYearsWindowId)
          .find(_.window.startYear == from) match
          case Some(w) => WindowChoice.Window(w.windowId, s"since $from")
          case None    => WindowChoice.NotMaterialized(s"since $from")
      case (None, None, Some(to)) => WindowChoice.NotMaterialized(s"until $to")
      case (None, None, None)     => WindowChoice.Window(allYearsWindowId, "no time given")

  private def range(from: Option[Int], to: Option[Int]): String =
    s"${from.fold("?")(_.toString)}-${to.fold("?")(_.toString)}"
