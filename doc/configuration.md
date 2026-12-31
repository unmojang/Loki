# Configuration

## JVM Arguments

Loki supports JVM arguments to enable or disable some behaviour.

- Use Authlib-Injector URL instead of `minecraft.api.*.host` parameters
  ```
  -DLoki.url=https://drasl.unmojang.org
  ```

- Enable debug mode (increased verbosity)
  ```
  -DLoki.debug=true
  ```

- Enable trace mode (maximum verbosity)
  ```
  -DLoki.trace=true
  ```

- Automatically update Loki in place on startup (skipped when offline)
  ```
  -DLoki.auto_update=true
  ```

- Re-enable chat restrictions
  ```
  -DLoki.chat_restrictions=true
  ```

- Disable the URL factory
  ```
  -DLoki.disable_factory=true
  ```

- Disable username-based profile lookups [^1]
  ```
  -DLoki.disable_profile_lookup=true
  ```

- Re-enable patchy (server blocking)
  ```
  -DLoki.enable_patchy=true
  ```

- Re-enable snooper
  ```
  -DLoki.enable_snooper=true
  ```

- Force the applet launcher to re-download the game, for pre-Beta 1.3 applet launchers that lack a "Force Update" option
  ```
  -DLoki.launcher_trigger_update=true
  ```

- Choose which Minecraft version the applet launcher runs, required since applet launchers have no version picker
  ```
  -DLoki.launcher_version=1.5.2
  ```

- Re-enable modded capes with username-based lookups (OptiFine, Cloaks+, etc.)
  ```
  -DLoki.modded_capes=true
  ```

- Replace Minecraft's default Java user agent with the Loki user agent [^2]
  ```
  -DLoki.modify_user_agent=true
  ```

- Refuse to connect when the API server's SSL certificate fails validation
  ```
  -DLoki.strict_ssl=true
  ```

- Re-enable the username validation added in 1.18.2 that kicks usernames containing invalid characters
  ```
  -DLoki.username_validation=true
  ```

- Verify signatures on player certificates [^3]
  ```
  -DLoki.verify_signatures=true
  ```

## Prefetched API Metadata

Loki reads the API metadata a launcher already fetched, in either of the properties authlib-injector takes:

```
-Dauthlibinjector.yggdrasil.prefetched=<base64 of the API metadata>
-Dorg.to2mbn.authlibinjector.config.prefetched=<the same, under the older name>
```

It is used in place of fetching the API metadata, so a session can start without waiting on the API server.

## Changing the Default API Servers

By default, Loki will use Mojang's API servers if none are provided. If you would like, you can change Loki's default API servers by editing `loki.properties` before compiling:

```
authlibInjectorAPIServer=drasl.unmojang.org
authHost=https://authserver.mojang.com
accountHost=https://api.mojang.com
sessionHost=https://sessionserver.mojang.com
servicesHost=https://api.minecraftservices.com
```

You can also override these properties within the build command:
```
ant -DauthlibInjectorAPIServer=https://drasl.unmojang.org/authlib-injector
```

`authlibInjectorAPIServer` is preferred when it is set, keep it empty if your API server does not support the authlib-injector API.

If you don't want to recompile Loki, you can instead edit the Loki jar's `META-INF/MANIFEST.MF`:

```
AuthlibInjectorAPIServer: 
AuthHost: https://drasl.unmojang.org/auth
AccountHost: https://drasl.unmojang.org/account
SessionHost: https://drasl.unmojang.org/session
ServicesHost: https://drasl.unmojang.org/services
```

[^1]: Username-based profile lookups allow for displaying textures on offline mode servers.
[^2]: This can confirm whether the API server blocks Java connections. This commonly happens when using Cloudflare.  See [troubleshooting](troubleshooting.md#loki-fails-to-connect-to-my-api-server).
[^3]: This option is **NOT** necessary to ensure the integrity of chat reports made to the API server from clients. It may not be supported on some API servers, and even if it is supported, it may kick [fallback API server](https://github.com/unmojang/drasl/blob/master/doc/configuration.md) players.
