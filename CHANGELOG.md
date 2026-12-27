# Changelog

Each version's section is shown in the app's update screen, so write it for listeners.

## 0.7.3
- Checking for updates no longer fails with a connection error while your internet is working. GitHub limits how often one internet address may ask, and the app now asks in a way that isn't limited like that.

## 0.7.2
- Google Cast devices that were missing from the list on some Wi-Fi networks, even with the phone on the same Wi-Fi, are found again.

## 0.7.1
- Casting no longer skips many stations that play fine on the phone. When a TV or speaker can't play a station itself, your phone now plays it and sends it the sound. This covers many Indian stations, TV channels and stations from your own lists.
- Moving quickly past stations while casting no longer makes the TV stop responding.
- KiwiSDR and FM-DX receivers can be cast without stopping right after they start. They begin with a few seconds of silence.
- The app remembers where it found your Google Cast devices, and also asks there when searching the Wi-Fi brings nothing.
- Changing stations quickly, for example with a headset button, could make the app jump back and forth between two stations without playing either. Fixed.
- The lock screen and headset controls no longer show the previous station's name when the new station has no picture.

## 0.7.0
- Cast to other devices: play stations on a TV or speaker that uses the same Wi-Fi. Use the cast button on any station, or the Cast to a device action with your screen reader.
- Works with Google Cast devices (Chromecast, Google TV, Nest speakers) and with DLNA devices, which include many smart TVs and network speakers.
- Google Cast devices can be found even on some Wi-Fi networks that lose their announcements.
- Swipe, headset and lock screen buttons still change the station, and the volume keys control the device you cast to.
- Choose This phone in the same list to stop casting. If the device disconnects by itself, playback pauses instead of starting on your phone's speaker.
- The Audio settings only change sound played on the phone itself.

## 0.6.0
- Two new kinds of station: live radio receivers that people share online. Turn them on in Settings under "Stations from".
  - KiwiSDR: shortwave receivers around the world, each on the frequency its owner picked.
  - FM-DX: FM tuners around the world. You hear whatever each one is tuned to right now.
- Receivers have only a few listener places, so a busy one is skipped, and a paused one is let go after half a minute. Press play to reconnect.
- Identify song: find out what's playing with Shazam. Use the music note button on any station, or the Identify song action with your screen reader. The station keeps playing while Shazam listens.
- Shazam listens through the microphone, so play through the phone's speaker, not headphones. Without Shazam, the Google app's song search is used if your phone has it; otherwise the app offers to get Shazam.

## 0.5.0
- New station sources besides Radio Browser: SomaFM, Radio Paradise and laut.fm. Turn them on in Settings under "Stations from".
- Turn on more than one source to mix their stations into one feed. Your region, language and genre choices still apply.
- When the feed mixes sources, each station shows which one it's from.
- Share links work for stations from every source.
- Add your own sources: paste a link to an M3U, PLS or JSON station list, a single stream, or a GitHub repository and browse it for playlists. Your sources mix into the feed like the others.
- Share your sources: each one has a Share button, and the link offers to add that station list on another phone. Stations from your sources can be shared too, and play even for people who don't have the list.
- TV channels and other video streams play their sound only, using as little data as the stream allows.
- Settings is now a short menu: Stations from, Feed, Audio and App each open a page of their own.

## 0.4.2
- Better with the Jieshuo screen reader: the mood button can now be reached, and swiping past the last button no longer skips to another station by accident.
- The mood and settings buttons now come first on the feed, and the Favorites heading first on the Favorites tab.

## 0.4.1
- Fixed: sound cut out when Even out loudness and Bass boost were both on. All audio enhancements now run through a single sound processor.

## 0.4.0
- The update screen is now a full page that lists what's new in every version since yours.
- Music pauses while the update screen is open, and carries on if you choose Later.
- New Audio settings, all off unless you turn them on:
  - Even out loudness keeps every station at a similar volume.
  - Bass boost gives a fuller low end.
  - Equalizer offers Voice clarity for talk and news radio, plus your phone's own presets.

## 0.3.0
- Favorites is now a feed of its own. Swipe, or use headset and lock screen buttons, to move between your favorite stations.
- Going back to the Feed tab carries on where you left off.
- The mood box always opens empty, with your current mood shown underneath.
- Fixed a crash when a narrow feed ran out of stations and started over.

## 0.2.0
- Tell us your mood: type a keyword like hindi, romantic or hip hop and the feed rebuilds around it.
- The app now updates itself from GitHub.
- Region detection, with settings for region, language and genre chosen from lists.
- Separate Feed and Favorites tabs.
