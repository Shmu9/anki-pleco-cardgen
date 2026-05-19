- generate visualisation based off IDS_OPERATORS = {
    "⿰": 2,
    "⿱": 2,
    "⿲": 3,
    "⿳": 3,
    "⿴": 2,
    "⿵": 2,
    "⿶": 2,
    "⿷": 2,
    "⿸": 2,
    "⿹": 2,
    "⿺": 2,
    "⿻": 2,
}
- click through results pages (paginate searchResults)
- search via pinyin + number for tone -> any pronunciation of the character
- maybe customise meaning based on position:
    position_hint TEXT NOT NULL DEFAULT 'any'
        CHECK (position_hint IN ('any', 'left', 'right', 'top', 'bottom', 'inside', 'outside', 'phonetic', 'semantic')),
- include whether character is ideogrammatic, phonetic + semantic, pictogram
- if phonetic + semantic -> label each component correspondingly
- include_in_generation for including user-defined component meaning in mnemonic generation
- better regex for username + email + password
- multi-thread server + db
- lazy load (have some characters available by default for explore pages)
- lazy load preferences for component/character/radical on explore and dictionary pages + button to add new meaning for radical
- load alternate definitions for component under standard definition
- refactor integ tests to call individual activities like RegisterActivity
- add comments and top suggested mnemonics per character/glyph
- Change path from /api/preferences/radicals -> /api/preferences/glyphs 
- ensure preferences requirements are enforced in backend as well
- cache dictionary query results on frontend
- search glyph definitions by glyph or meaning
- remove from localstorage the session token after logging out
- ensure db doesn't accumulate dead sessions
- have "prompt inputs" for mnemonic generation look like the IDS breakdown card -> have users select preference of which glyph components they want in the mnemonic
- "add preferred definitions" -> "edit definition preferences" after adding one
- ensure when packaging/containerising the app for deployment, that the ollama URL is guaranteed
- Allow enter to submit for mnemonics generation
- Add TTL on mnemonic generation runs
- Allow heavily rate-limited access to mnemonic generation (no sign in)
- Localstorage for generated mnemonic to avoid losing work
- Refactor tests to use actual class instead of weird PRIVATE_METHODS.invokeString antipattern


