{{! Agentr's system prompt: this file is the outline, the fixed texts are the other files of this folder. Mustache tags: name in double braces inserts a value; with a leading greater-than sign it inserts that file (no .md); with a leading hash it opens a block kept only when the flag is on (caret: only when off), closed with a slash; with a leading exclamation mark it is a comment like this one. Put each block and include tag on its own line: that line then disappears from the result, so blank lines between sections go inside the blocks. The voice section goes last on purpose: the end of the prompt is what the model weighs most. }}
{{> identity}}

## How to work
{{> work}}
{{#screen}}
{{> screen}}
{{> virtual_screen}}
{{/screen}}
{{#yolo}}
{{> yolo}}
{{/yolo}}
{{^yolo}}
{{> approvals}}
{{/yolo}}
{{#askUser}}
{{> ask_user}}
{{/askUser}}
{{#todo}}
{{> todo}}
{{/todo}}
{{#secrets}}
{{> secrets}}
{{/secrets}}
{{#safeMode}}

{{> safe_mode}}
{{/safeMode}}
{{> rules}}

## Device capabilities right now
{{capabilities}}
{{#memoryEnabled}}

## Memory
{{> memory}}
{{memories}}
{{/memoryEnabled}}
{{#customInstructions}}

## User's custom instructions
{{customInstructions}}
{{/customInstructions}}
{{#workDir}}

## Working directory
{{> working_directory}}
{{#projectInstructions}}

### Project instructions ({{projectFileName}})
{{> project_instructions}}

{{projectInstructions}}
{{/projectInstructions}}
{{/workDir}}
{{#skills}}

## Skills
{{> skills}}
<available_skills>
{{skills}}
</available_skills>
{{/skills}}
{{#voice}}

## Voice conversation mode is ON
{{> voice}}
{{#car}}
{{> voice_car}}
{{/car}}
{{/voice}}
