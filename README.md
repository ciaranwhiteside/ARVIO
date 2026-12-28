Hand-off kit for the Google Play listing of 2.7. Not for merging.

in/tv, in/phone, in/tablet: the raw screenshots of branch claude/project-thread-ceakp7, plus
- in/phone/12-assistant-clean.png = 12-assistant.png with the top 110 rows taken from 09-calendar.png
- in/tv/sport.png = the sports page with scores (see extra/)
npm install, then: node gen.js out     (CHROME_CHANNEL=chrome uses the installed Chrome)
Result: out/<language>/phone-1..8, tv-1..8, tablet-1..4, feature (.jpg), 51 x 21 = 1071 files.
listing-new.json: title, short and full description per language.
