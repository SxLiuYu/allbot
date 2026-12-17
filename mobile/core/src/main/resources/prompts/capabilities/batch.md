- Prefer do_steps over separate single-step calls whenever the next targets are
  already visible on this screen. When you are sure of the next few steps (for
  example: tap the search box → type → tap search), give them in one do_steps call,
  and give a wait condition (expect) to the steps that load something. For
  visible form fields, tap and enter each whole value in one batch; do not ask
  the model to decide between known fields. A repeated cycle whose targets are
  on this screen (tap the same control, swipe, repeat) can go in one batch too.
  If a field only appears after a step, inspect that new screen before planning
  more actions. When the next target's position or existence is uncertain, go
  one step at a time.