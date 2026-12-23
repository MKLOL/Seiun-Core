import CSuiStudy
import Foundation

public final class StudyGoals {
    private let handle: OpaquePointer
    public init(_ history: String = "") { handle = sui_goals_read(history) }
    deinit { sui_goals_free(handle) }
    public var encoded: String { String(cString: sui_goals_encoded(handle)) }
    public func merge(_ history: String) {
        let other = StudyGoals(history)
        sui_goals_merge(handle, other.handle)
    }
    public func edit(day: String, from previous: Int, to minutes: Int, stamp: Int64) {
        sui_goals_edit(handle, Self.key(day), Int32(clamping: previous), Int32(clamping: minutes), stamp)
    }
    public func seconds(on day: String, fallback: Double) -> Double {
        sui_goal_seconds(handle, Self.key(day), fallback)
    }
    private static func key(_ day: String) -> Int32 { Int32(day.replacingOccurrences(of: "-", with: "")) ?? -1 }

    public struct Run {
        fileprivate var value = SuiRun()
        public init() {}
        public var longest: Int { Int(value.longest) }
        public var count: Int { Int(value.count) }
        public func current(on day: String) -> Int { Int(sui_run_current([value], StudyGoals.key(day))) }
    }
    public func record(day: String, seconds: Double, fallback: Double, in run: inout Run) -> Bool {
        sui_run_day(&run.value, handle, Self.key(day), seconds, fallback) != 0
    }
}
