# Rafiq

A little golden orb that rolls next to you in Minecraft. It listens to
you, talks back in Saudi Arabic or English, and looks at your screen
before it answers, so when you ask "can you see that?" it actually
checks first.

![Rafiq at night](docs/images/orb-jungle-night.png)

It rolls on the ground, blinks, and its mouth moves when it talks. Tell
it to follow you, stay put, come over, roll to that tree, or hit the
zombie, and it does it. The voice comes from the orb itself, so it
sounds close when it is close and far when it is far.

![Rafiq indoors](docs/images/orb-in-house.png)

It is client-side only, so it works in singleplayer and on servers
without installing anything on the server. Your friends will not see
the orb, only you will.

## Install

You need Minecraft 1.21.1, Fabric Loader, Fabric API, and a free
Gemini API key from Google AI Studio.

1. Put the jar in your `mods` folder.
2. In game, press **F8**, paste your key, save, and turn Rafiq on.
3. Talk to it.

**F8** settings, **N** on/off, **V** push-to-talk, **M** mute.
Headphones help, so it does not hear itself.

The bar above your hearts shows what it hears from you while you talk.

![Voice bar](docs/images/voice-bar.png)

## Notes

Your voice and screen frames go to Google, that is how it hears and
sees. On the free tier Google may use that content to improve its
products. Your key stays on your computer.

If something breaks, check `logs/rafiq.log` and attach it to an issue.

MIT license. Have fun.
