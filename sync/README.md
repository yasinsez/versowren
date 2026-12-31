# Versowren sync server

A small Cloudflare Worker with a D1 database. It stores sealed records and cannot read them: titles, notes and positions are encrypted on your devices with a key made from your sync code.

It can still see how many records you have, their approximate sizes, and when they change.

## Set up

You need Node.js and a Cloudflare account.

1. Install and sign in:

       npm install
       npx wrangler login

2. Create the database, then copy the `database_id` it prints into `wrangler.jsonc`:

       npx wrangler d1 create leafmark

   To keep the id out of git, put it in a copy named `wrangler.local.jsonc` instead. `npm run deploy` uses that file when it exists; add `-c wrangler.local.jsonc` to other `wrangler` commands.

3. Create the tables and publish the Worker. This prints the server address:

       npm run deploy

4. Choose a sign-up password. Without it, nobody can start a new sync on your server:

       npx wrangler secret put SIGNUP_PASSWORD

5. On the first device, open Versowren's settings, choose to set up sync, and enter the address and password.
6. On that device choose **Add a device**, and paste the pairing text into Versowren on the other one.

Keep the pairing text private. It unlocks everything you sync, and it cannot be recovered if every device loses it.

## Test

    npm test

Runs the Worker and a local database on this computer, with the real client code from `../engine`.
