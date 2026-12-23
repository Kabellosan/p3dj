// Where the app finds out what P3 is playing (the small function in supabase/functions/p3-nowplaying).
window.P3DJ_CONFIG = {
  nowPlayingUrl: "https://rvfwmmctqndfqvbuuoyi.supabase.co/functions/v1/p3-nowplaying",
  // Shared Spotify app, so friends only need to tap "Connect Spotify". Not a secret.
  // Each friend must be added under User Management in the Spotify dashboard (see README).
  spotifyClientId: "ee30266f5e654b2a8f222e47efe0cff9",
  // DR's own stream address for each channel: https://live-icy.dr.dk/A/<code>.mp3 (from dr.dk/lyd).
  // The Supabase function and the Android app's Channels.kt have the same list.
  streamBase: "https://live-icy.dr.dk/A/",
  channels: [
    { id: "p3", name: "P3", code: "A05H" },
    { id: "p1", name: "P1", code: "A03H" },
    { id: "p2", name: "P2", code: "A04H" },
    { id: "p4kbh", name: "P4 København", code: "A08H" },
    { id: "p4sjaelland", name: "P4 Sjælland", code: "A11H" },
    { id: "p4fyn", name: "P4 Fyn", code: "A07H" },
    { id: "p4aarhus", name: "P4 Østjylland", code: "A14H" },
    { id: "p4vest", name: "P4 Midt & Vest", code: "A09H" },
    { id: "p4nord", name: "P4 Nordjylland", code: "A10H" },
    { id: "p4trekanten", name: "P4 Trekanten", code: "A13H" },
    { id: "p4syd", name: "P4 Syd", code: "A12H" },
    { id: "p4esbjerg", name: "P4 Esbjerg", code: "A15H" },
    { id: "p4bornholm", name: "P4 Bornholm", code: "A06H" },
    { id: "p5kbh", name: "P5 København", code: "A28H" },
    { id: "p5sjaelland", name: "P5 Sjælland", code: "A19H" },
    { id: "p5fyn", name: "P5 Fyn", code: "A02H" },
    { id: "p5aarhus", name: "P5 Østjylland", code: "A24H" },
    { id: "p5vest", name: "P5 Midt & Vest", code: "A17H" },
    { id: "p5nord", name: "P5 Nordjylland", code: "A18H" },
    { id: "p5trekanten", name: "P5 Trekanten", code: "A23H" },
    { id: "p5syd", name: "P5 Syd", code: "A20H" },
    { id: "p5esbjerg", name: "P5 Esbjerg", code: "A26H" },
    { id: "p5bornholm", name: "P5 Bornholm", code: "A30H" },
    { id: "p6", name: "P6 Beat", code: "A29H" },
    { id: "p8", name: "P8 Jazz", code: "A22H" },
  ],
};
