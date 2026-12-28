//! A controller as a mouse. Holding Start for a second switches it on, holding it again switches
//! it off. Left stick moves the pointer, right stick scrolls, A and B are the mouse buttons.
//!
//! The controller is read through XInput, so only controllers that Windows sees as Xbox ones work.
//! Games still get every button: Windows gives no way to hide them without another driver.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
    INPUT, INPUT_0, INPUT_MOUSE, MOUSE_EVENT_FLAGS, MOUSEEVENTF_HWHEEL, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP,
    MOUSEEVENTF_MOVE, MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP, MOUSEEVENTF_WHEEL, MOUSEINPUT, SendInput,
};
use windows_sys::Win32::UI::Input::XboxController::{XINPUT_STATE, XINPUT_VIBRATION, XInputGetState, XInputSetState};

use crate::Log;

const START: u16 = 0x0010;
const A: u16 = 0x1000;
const B: u16 = 0x2000;

const HOLD: Duration = Duration::from_secs(1);
/// A longer gap between two reads counts as this much, so that a stalled PC cannot make the
/// pointer jump or a short press count as a long one.
const LONGEST_STEP: Duration = Duration::from_millis(50);
/// Sticks rarely rest at zero.
const DEADZONE: f32 = 0.24;
/// Pixels per second with the stick all the way out.
const POINTER_SPEED: f32 = 1400.0;
/// Wheel units per second with the stick all the way out; one notch is 120.
const SCROLL_SPEED: f32 = 1400.0;

#[derive(Clone, Copy, Debug, Default)]
struct Pad {
    buttons: u16,
    left: (i16, i16),
    right: (i16, i16),
}

#[derive(Clone, Copy, Debug, PartialEq)]
enum Action {
    Switched(bool),
    Move(i32, i32),
    /// Up and right are positive.
    Scroll(i32, i32),
    Left(bool),
    Right(bool),
}

/// What one controller's readings mean. No Windows calls, so that it can be tested.
#[derive(Default)]
struct Mapper {
    on: bool,
    /// How long Start has been down on its own.
    held: Option<Duration>,
    /// Start has switched and has to come up before it can again.
    used: bool,
    left: bool,
    right: bool,
    /// The parts of a pixel and of a wheel unit not sent yet.
    rest: [f32; 4],
}

impl Mapper {
    fn step(&mut self, pad: Pad, elapsed: Duration, out: &mut Vec<Action>) {
        let elapsed = elapsed.min(LONGEST_STEP);
        if pad.buttons & START == 0 {
            (self.held, self.used) = (None, false);
        } else if pad.buttons != START {
            // Together with another button it is a game's shortcut, not a request for the mouse.
            self.held = None;
        } else if !self.used {
            let held = self.held.map_or(Duration::ZERO, |held| held + elapsed);
            self.held = Some(held);
            if held >= HOLD {
                self.used = true;
                if self.on {
                    self.release(out);
                } else {
                    self.on = true;
                }
                out.push(Action::Switched(self.on));
            }
        }
        if !self.on {
            return;
        }
        let (left, right) = (pad.buttons & A != 0, pad.buttons & B != 0);
        if left != self.left {
            self.left = left;
            out.push(Action::Left(left));
        }
        if right != self.right {
            self.right = right;
            out.push(Action::Right(right));
        }
        let time = elapsed.as_secs_f32();
        let (x, y) = push(pad.left);
        let (across, up) = push(pad.right);
        // Screen y grows downwards, stick y upwards.
        let dx = self.whole(0, x * POINTER_SPEED * time);
        let dy = self.whole(1, -y * POINTER_SPEED * time);
        if (dx, dy) != (0, 0) {
            out.push(Action::Move(dx, dy));
        }
        let wheel = self.whole(2, up * SCROLL_SPEED * time);
        let tilt = self.whole(3, across * SCROLL_SPEED * time);
        if (wheel, tilt) != (0, 0) {
            out.push(Action::Scroll(wheel, tilt));
        }
    }

    fn whole(&mut self, index: usize, amount: f32) -> i32 {
        let total = self.rest[index] + amount;
        let whole = total.trunc();
        self.rest[index] = total - whole;
        whole as i32
    }

    /// Leaves the mouse mode and lets go of whatever is held.
    fn release(&mut self, out: &mut Vec<Action>) {
        if self.left {
            out.push(Action::Left(false));
        }
        if self.right {
            out.push(Action::Right(false));
        }
        (self.on, self.left, self.right, self.rest) = (false, false, false, [0.0; 4]);
    }
}

/// A stick as -1..1 each way, with a dead middle and finer control near it.
fn push((x, y): (i16, i16)) -> (f32, f32) {
    let (x, y) = (f32::from(x) / 32767.0, f32::from(y) / 32767.0);
    let length = x.hypot(y);
    if length <= DEADZONE {
        return (0.0, 0.0);
    }
    let strength = ((length - DEADZONE) / (1.0 - DEADZONE)).min(1.0).powi(2);
    (x / length * strength, y / length * strength)
}

fn read(slot: u32) -> Option<Pad> {
    // SAFETY: a plain structure that the call fills.
    let state = unsafe {
        let mut state: XINPUT_STATE = std::mem::zeroed();
        (XInputGetState(slot, &mut state) == 0).then_some(state)
    }?;
    let pad = state.Gamepad;
    Some(Pad { buttons: pad.wButtons, left: (pad.sThumbLX, pad.sThumbLY), right: (pad.sThumbRX, pad.sThumbRY) })
}

fn rumble(slot: u32, speed: u16) {
    let vibration = XINPUT_VIBRATION { wLeftMotorSpeed: speed, wRightMotorSpeed: speed };
    // SAFETY: the structure outlives the call.
    unsafe { XInputSetState(slot, &vibration) };
}

fn mouse(flags: MOUSE_EVENT_FLAGS, dx: i32, dy: i32, data: i32) {
    let input = INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 { mi: MOUSEINPUT { dx, dy, mouseData: data as u32, dwFlags: flags, time: 0, dwExtraInfo: 0 } },
    };
    // Refused without harm while a program running as administrator is in front.
    // SAFETY: one structure of the size that is passed.
    unsafe { SendInput(1, &input, size_of::<INPUT>() as i32) };
}

fn send(action: Action) {
    match action {
        Action::Switched(_) => {}
        Action::Move(dx, dy) => mouse(MOUSEEVENTF_MOVE, dx, dy, 0),
        Action::Scroll(wheel, tilt) => {
            if wheel != 0 {
                mouse(MOUSEEVENTF_WHEEL, 0, 0, wheel);
            }
            if tilt != 0 {
                mouse(MOUSEEVENTF_HWHEEL, 0, 0, tilt);
            }
        }
        Action::Left(down) => mouse(if down { MOUSEEVENTF_LEFTDOWN } else { MOUSEEVENTF_LEFTUP }, 0, 0, 0),
        Action::Right(down) => mouse(if down { MOUSEEVENTF_RIGHTDOWN } else { MOUSEEVENTF_RIGHTUP }, 0, 0, 0),
    }
}

/// One of XInput's four places.
#[derive(Default)]
struct Slot {
    connected: bool,
    mapper: Mapper,
    buzz_until: Option<Instant>,
}

impl Slot {
    fn drop_controller(&mut self, number: u32, actions: &mut Vec<Action>) {
        self.mapper.release(actions);
        actions.drain(..).for_each(send);
        if self.buzz_until.take().is_some() {
            rumble(number, 0);
        }
        *self = Slot::default();
    }
}

fn watch(wanted: &AtomicBool, stop: &AtomicBool, log: &Log) {
    let mut slots: [Slot; 4] = Default::default();
    let mut actions = Vec::new();
    let mut last = Instant::now();
    let mut next_search = last;
    loop {
        if stop.load(Ordering::SeqCst) || !wanted.load(Ordering::SeqCst) {
            for (number, slot) in (0..).zip(slots.iter_mut()) {
                slot.drop_controller(number, &mut actions);
            }
            if stop.load(Ordering::SeqCst) {
                return;
            }
            // Nothing to do until a controller is attached: no timer, no processor time.
            thread::park();
            last = Instant::now();
            next_search = last;
            continue;
        }
        let now = Instant::now();
        let elapsed = now - last;
        last = now;
        // Asking about an empty place is slow, so those are only asked now and then.
        let search = now >= next_search;
        if search {
            next_search = now + Duration::from_secs(2);
        }
        for (number, slot) in (0..).zip(slots.iter_mut()) {
            if !slot.connected && !search {
                continue;
            }
            let Some(pad) = read(number) else {
                if slot.connected {
                    slot.drop_controller(number, &mut actions);
                }
                continue;
            };
            slot.connected = true;
            slot.mapper.step(pad, elapsed, &mut actions);
            for action in actions.drain(..) {
                if let Action::Switched(on) = action {
                    log(if on { "a controller is now the mouse" } else { "the controller is a controller again" });
                    // A longer buzz for on, a short one for off.
                    rumble(number, 40_000);
                    slot.buzz_until = Some(now + Duration::from_millis(if on { 300 } else { 120 }));
                }
                send(action);
            }
            if slot.buzz_until.is_some_and(|until| now >= until) {
                rumble(number, 0);
                slot.buzz_until = None;
            }
        }
        let moving = slots.iter().any(|s| s.mapper.on);
        thread::sleep(Duration::from_millis(if moving { 8 } else { 30 }));
    }
}

/// The thread that reads the controllers. It sleeps until [`MouseMode::set`] wakes it.
pub struct MouseMode {
    wanted: Arc<AtomicBool>,
    stop: Arc<AtomicBool>,
    thread: std::sync::Mutex<Option<JoinHandle<()>>>,
}

impl MouseMode {
    pub fn start(log: Log) -> MouseMode {
        let (wanted, stop) = (Arc::new(AtomicBool::new(false)), Arc::new(AtomicBool::new(false)));
        let flags = (wanted.clone(), stop.clone());
        let thread = thread::spawn(move || watch(&flags.0, &flags.1, &log));
        MouseMode { wanted, stop, thread: std::sync::Mutex::new(Some(thread)) }
    }

    /// Whether controllers are to be read: the setting is on and a device is attached.
    pub fn set(&self, wanted: bool) {
        if self.wanted.swap(wanted, Ordering::SeqCst) != wanted
            && let Some(thread) = self.thread.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
        {
            thread.thread().unpark();
        }
    }

    /// Lets go of any held mouse button and ends the thread.
    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(thread) = self.thread.lock().unwrap_or_else(|e| e.into_inner()).take() {
            thread.thread().unpark();
            let _ = thread.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const TICK: Duration = Duration::from_millis(10);

    fn pad(buttons: u16) -> Pad {
        Pad { buttons, ..Pad::default() }
    }

    fn run(mapper: &mut Mapper, pad: Pad, time: Duration) -> Vec<Action> {
        let mut out = Vec::new();
        for _ in 0..time.as_millis() / TICK.as_millis() {
            mapper.step(pad, TICK, &mut out);
        }
        out
    }

    /// Switched on, with Start let go again.
    fn on() -> Mapper {
        let mut mapper = Mapper::default();
        assert_eq!(run(&mut mapper, pad(START), Duration::from_millis(1100)), [Action::Switched(true)]);
        run(&mut mapper, pad(0), TICK);
        mapper
    }

    #[test]
    fn only_a_long_press_of_start_alone_switches() {
        let mut mapper = Mapper::default();
        assert!(run(&mut mapper, pad(START), Duration::from_millis(900)).is_empty());
        assert!(run(&mut mapper, pad(0), TICK).is_empty());
        assert!(run(&mut mapper, pad(START), Duration::from_millis(900)).is_empty());
        run(&mut mapper, pad(0), TICK);
        assert!(run(&mut mapper, pad(START | A), Duration::from_secs(3)).is_empty());
        // Held on and on, it switches once.
        run(&mut mapper, pad(0), TICK);
        assert_eq!(run(&mut mapper, pad(START), Duration::from_secs(5)), [Action::Switched(true)]);
        run(&mut mapper, pad(0), TICK);
        assert_eq!(run(&mut mapper, pad(START), Duration::from_secs(2)), [Action::Switched(false)]);
    }

    #[test]
    fn a_stalled_pc_does_not_make_a_short_press_long() {
        let mut mapper = Mapper::default();
        let mut out = Vec::new();
        mapper.step(pad(START), TICK, &mut out);
        mapper.step(pad(START), Duration::from_secs(10), &mut out);
        assert!(out.is_empty());
    }

    #[test]
    fn nothing_reaches_the_mouse_while_off() {
        let stick = Pad { buttons: A | B, left: (32767, 0), right: (0, 32767) };
        assert!(run(&mut Mapper::default(), stick, Duration::from_secs(1)).is_empty());
    }

    #[test]
    fn the_buttons_click_and_can_be_held() {
        let mut mapper = on();
        assert_eq!(run(&mut mapper, pad(A), Duration::from_secs(1)), [Action::Left(true)]);
        assert_eq!(run(&mut mapper, pad(B), TICK), [Action::Left(false), Action::Right(true)]);
        assert_eq!(run(&mut mapper, pad(0), TICK), [Action::Right(false)]);
    }

    #[test]
    fn leaving_lets_go_of_held_buttons() {
        let mut mapper = on();
        run(&mut mapper, pad(A | B), TICK);
        let mut out = Vec::new();
        mapper.release(&mut out);
        assert_eq!(out, [Action::Left(false), Action::Right(false)]);
        assert!(!mapper.on);
    }

    #[test]
    fn the_sticks_move_and_scroll_the_right_way() {
        let second = Duration::from_secs(1);
        let total = |pad: Pad| {
            let mut sum = (0, 0, 0, 0);
            for action in run(&mut on(), pad, second) {
                match action {
                    Action::Move(x, y) => (sum.0, sum.1) = (sum.0 + x, sum.1 + y),
                    Action::Scroll(wheel, tilt) => (sum.2, sum.3) = (sum.2 + wheel, sum.3 + tilt),
                    other => panic!("{other:?}"),
                }
            }
            sum
        };
        let (x, y, ..) = total(Pad { left: (32767, 0), ..Pad::default() });
        assert!((1390..=1400).contains(&x) && y == 0, "{x} {y}");
        // Stick up, pointer up.
        assert!(total(Pad { left: (0, 32767), ..Pad::default() }).1 < -1390);
        let (.., wheel, tilt) = total(Pad { right: (0, -32768), ..Pad::default() });
        assert!(wheel < -1390 && tilt == 0, "{wheel} {tilt}");
        assert!(total(Pad { right: (32767, 0), ..Pad::default() }).3 > 1390);
        // A resting stick does nothing; a slight push moves slowly.
        assert_eq!(total(Pad { left: (5000, -5000), right: (6000, 0), ..Pad::default() }), (0, 0, 0, 0));
        let slight = total(Pad { left: (12000, 0), ..Pad::default() }).0;
        assert!((1..100).contains(&slight), "{slight}");
    }
}
