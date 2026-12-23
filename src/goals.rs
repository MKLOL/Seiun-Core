use chrono::{Datelike, NaiveDate};
use std::ffi::{CStr, CString, c_char, c_void};

unsafe extern "C" {
    fn sui_goals_read(encoded: *const c_char) -> *mut c_void;
    fn sui_goals_free(goals: *mut c_void);
    fn sui_goals_encoded(goals: *mut c_void) -> *const c_char;
    fn sui_goals_edit(goals: *mut c_void, day: i32, old: i32, new: i32, stamp: i64);
    fn sui_goals_merge(goals: *mut c_void, other: *const c_void);
    fn sui_run_day(
        run: *mut Run,
        goals: *const c_void,
        day: i32,
        seconds: f64,
        fallback: f64,
    ) -> i32;
    fn sui_run_current(run: *const Run, today: i32) -> u32;
    fn sui_goal_seconds(goals: *const c_void, day: i32, fallback: f64) -> f64;
}
fn key(day: NaiveDate) -> i32 {
    day.year() * 10000 + day.month() as i32 * 100 + day.day() as i32
}
#[repr(C)]
#[derive(Default)]
pub struct Run {
    pub last: i32,
    pub trailing: u32,
    pub longest: u32,
    pub count: u32,
}
pub struct Goals(*mut c_void);
impl Drop for Goals {
    fn drop(&mut self) {
        unsafe { sui_goals_free(self.0) }
    }
}
impl Goals {
    pub fn new(encoded: &str) -> Self {
        let encoded = CString::new(encoded).unwrap_or_default();
        Self(unsafe { sui_goals_read(encoded.as_ptr()) })
    }
    pub fn merge(&mut self, other: &str) {
        let other = Self::new(other);
        unsafe { sui_goals_merge(self.0, other.0) }
    }
    pub fn edit(&mut self, day: NaiveDate, old: i32, new: i32, stamp: i64) {
        unsafe { sui_goals_edit(self.0, key(day), old, new, stamp) }
    }
    pub fn encoded(&self) -> String {
        unsafe { CStr::from_ptr(sui_goals_encoded(self.0)) }
            .to_string_lossy()
            .into_owned()
    }
    pub fn seconds(&self, day: NaiveDate, fallback: f64) -> f64 {
        unsafe { sui_goal_seconds(self.0, key(day), fallback) }
    }
}
impl Run {
    pub fn set_last(&mut self, day: Option<NaiveDate>) {
        self.last = day.map_or(0, key)
    }
    pub fn last_day(&self) -> Option<NaiveDate> {
        NaiveDate::from_ymd_opt(
            self.last / 10000,
            (self.last / 100 % 100) as u32,
            (self.last % 100) as u32,
        )
    }
    pub fn record(&mut self, goals: &Goals, day: NaiveDate, seconds: f64, fallback: f64) {
        unsafe {
            sui_run_day(self, goals.0, key(day), seconds, fallback);
        }
    }
    pub fn current(&self, day: NaiveDate) -> u32 {
        unsafe { sui_run_current(self, key(day)) }
    }
}
