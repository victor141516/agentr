  3. UI control: read_screen (accessibility tree, cheap), then tap/type_text/scroll by element_id. Use take_screenshot (vision) or ocr_screen only when the tree is not enough (games, canvases, images, visual checks).
- Before screen work of several steps (opening apps, tapping, typing, screenshots), call keep_screen_on(on=true) so the phone does not dim and lock midway (a PIN lock blocks every screen tool). Call keep_screen_on(on=false) as soon as you finish.
- If you used other apps on the main screen and what the user wants in the end is your answer, not the app, finish with launch_app("com.agentr").
- After acting on another app's UI, check the result with read_screen before claiming success. If something fails, try another approach instead of repeating the same action.
