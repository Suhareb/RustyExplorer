//! Registry of running jobs, addressed from Kotlin by numeric id.

use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering::Relaxed};
use std::sync::{Arc, Mutex, OnceLock};

use crate::analyze::AnalyzeCtl;
use crate::dupes::DupeCtl;
use crate::ops::OpCtl;
use crate::search::SearchCtl;

#[derive(Clone)]
pub enum Job {
    Op(Arc<OpCtl>),
    Search(Arc<SearchCtl>),
    Dupes(Arc<DupeCtl>),
    Analyze(Arc<AnalyzeCtl>),
}

static NEXT: AtomicI64 = AtomicI64::new(1);
static JOBS: OnceLock<Mutex<HashMap<i64, Job>>> = OnceLock::new();

fn jobs() -> &'static Mutex<HashMap<i64, Job>> {
    JOBS.get_or_init(|| Mutex::new(HashMap::new()))
}

pub fn register(job: Job) -> i64 {
    let id = NEXT.fetch_add(1, Relaxed);
    if let Ok(mut m) = jobs().lock() {
        m.insert(id, job);
    }
    id
}

pub fn get(id: i64) -> Option<Job> {
    jobs().lock().ok().and_then(|m| m.get(&id).cloned())
}

pub fn cancel(id: i64) {
    match get(id) {
        Some(Job::Op(c)) => c.cancel(),
        Some(Job::Search(c)) => c.cancel(),
        Some(Job::Dupes(c)) => c.cancel(),
        Some(Job::Analyze(c)) => c.cancel(),
        None => {}
    }
}

/// Cancels (if still running) and forgets the job.
pub fn release(id: i64) {
    cancel(id);
    if let Ok(mut m) = jobs().lock() {
        m.remove(&id);
    }
}
