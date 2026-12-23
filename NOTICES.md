# Third-party notices

## Dictionary

The built-in dictionary (`app/src/main/assets/dict.bin`) is made from Open English WordNet 2026 Plus, copyright the Open English WordNet team, under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). It is derived from Princeton WordNet, copyright Princeton University, under the [WordNet License](https://wordnet.princeton.edu/license-and-commercial-use). Changes: converted to a compact format, with some fields left out and examples shortened to one per meaning.

The notice that must travel with the data:

```text
This software and database is being provided to you, the LICENSEE, by
the Open English Wordnet team under the Creative Commons Attribution 4.0
International License (CC-BY 4.0).

Open English Wordnet 2026 Copyright 2026 by the Open English Wordnet team.

Permission to use, copy, modify and distribute this software and
database and its documentation for any purpose and without fee or
royalty is hereby granted, provided that you agree to comply with
the following copyright notice and statements, including the disclaimer,
and that the same appear on ALL copies of the software, database and
documentation, including modifications that you make for internal
use or for distribution.

WordNet 3.1 Copyright 2011 by Princeton University.  All rights reserved.

THIS SOFTWARE AND DATABASE IS PROVIDED "AS IS" AND PRINCETON
UNIVERSITY MAKES NO REPRESENTATIONS OR WARRANTIES, EXPRESS OR
IMPLIED.  BY WAY OF EXAMPLE, BUT NOT LIMITATION, PRINCETON
UNIVERSITY MAKES NO REPRESENTATIONS OR WARRANTIES OF MERCHANT-
ABILITY OR FITNESS FOR ANY PARTICULAR PURPOSE OR THAT THE USE
OF THE LICENSED SOFTWARE, DATABASE OR DOCUMENTATION WILL NOT
INFRINGE ANY THIRD PARTY PATENTS, COPYRIGHTS, TRADEMARKS OR
OTHER RIGHTS.

The name of Princeton University or Princeton may not be used in
advertising or publicity pertaining to distribution of the software
and/or database.  Title to copyright in this software, database and
any associated documentation shall at all times remain with
Princeton University and LICENSEE agrees to preserve same.
```

## Build tools

The Gradle wrapper (`gradlew`, `gradlew.bat`, `gradle/wrapper/`) is under Apache-2.0. The sync server's npm packages are only used for development and are not included here.

## Android libraries

AndroidX, Jetpack Compose, Kotlin and Kotlin coroutines are under Apache-2.0. Google ML Kit Translation is proprietary and used under the [ML Kit terms](https://developers.google.com/ml-kit/terms).

## Rust crates

- adler2 2.0.1: 0BSD OR MIT OR Apache-2.0
- aead 0.5.2: MIT OR Apache-2.0
- aes 0.8.4: MIT OR Apache-2.0
- aho-corasick 1.1.5: Unlicense OR MIT
- android_system_properties 0.1.7: MIT OR Apache-2.0
- arrayvec 0.7.9: MIT OR Apache-2.0
- autocfg 1.5.2: Apache-2.0 OR MIT
- base64 0.22.1: MIT OR Apache-2.0
- bitflags 2.13.2: MIT OR Apache-2.0
- blake2s_simd 1.0.5: MIT
- block-buffer 0.10.4: MIT OR Apache-2.0
- block-padding 0.3.3: MIT OR Apache-2.0
- bumpalo 3.20.4: MIT OR Apache-2.0
- bytecount 0.6.9: Apache-2.0/MIT
- bytemuck 1.25.2: Zlib OR Apache-2.0 OR MIT
- bytes 1.12.2: MIT
- cbc 0.1.2: MIT OR Apache-2.0
- cc 1.15.0: MIT OR Apache-2.0
- cesu8 1.1.0: Apache-2.0/MIT
- cfg-if 1.0.5: MIT OR Apache-2.0
- cfg_aliases 0.2.2: MIT
- chacha20 0.9.1: Apache-2.0 OR MIT
- chacha20poly1305 0.10.1: Apache-2.0 OR MIT
- chardetng 0.1.17: Apache-2.0 OR MIT
- chardetng 1.0.0: Apache-2.0 OR MIT
- chrono 0.4.46: MIT OR Apache-2.0
- cipher 0.4.4: MIT OR Apache-2.0
- combine 4.6.10: MIT
- constant_time_eq 0.4.2: CC0-1.0 OR MIT-0 OR Apache-2.0
- constant_time_eq 0.6.2: CC0-1.0 OR MIT-0 OR Apache-2.0
- core-foundation-sys 0.8.7: MIT OR Apache-2.0
- core_detect 1.0.0: MIT/Apache-2.0
- cpufeatures 0.2.17: MIT OR Apache-2.0
- crc32fast 1.5.6: MIT OR Apache-2.0
- crypto-common 0.1.7: MIT OR Apache-2.0
- digest 0.10.7: MIT OR Apache-2.0
- djvu-bitmap 0.46.0: MIT
- djvu-bzz 0.46.0: MIT
- djvu-iff 0.46.0: MIT
- djvu-iw44 0.46.0: MIT
- djvu-jb2 0.46.0: MIT
- djvu-pixmap 0.46.0: MIT
- djvu-rs 0.46.0: MIT
- djvu-zp 0.46.0: MIT
- ecb 0.1.2: MIT
- encoding_rs 0.8.44: (Apache-2.0 OR MIT) AND BSD-3-Clause
- equivalent 1.0.3: Apache-2.0 OR MIT
- errno 0.3.15: MIT OR Apache-2.0
- fdeflate 0.3.7: MIT OR Apache-2.0
- find-msvc-tools 0.1.18: MIT OR Apache-2.0
- flate2 1.1.11: MIT OR Apache-2.0
- futures-core 0.3.34: MIT OR Apache-2.0
- futures-task 0.3.34: MIT OR Apache-2.0
- futures-util 0.3.34: MIT OR Apache-2.0
- generic-array 0.14.7: MIT
- getrandom 0.2.17: MIT OR Apache-2.0
- getrandom 0.3.4: MIT OR Apache-2.0
- getrandom 0.4.4: MIT OR Apache-2.0
- hashbrown 0.17.2: MIT OR Apache-2.0
- hkdf 0.12.4: MIT OR Apache-2.0
- hmac 0.12.1: MIT OR Apache-2.0
- iana-time-zone 0.1.65: MIT OR Apache-2.0
- iana-time-zone-haiku 0.1.2: MIT OR Apache-2.0
- indexmap 2.15.0: Apache-2.0 OR MIT
- inout 0.1.4: MIT OR Apache-2.0
- itoa 1.0.19: MIT OR Apache-2.0
- jni 0.21.1: MIT/Apache-2.0
- jni-sys 0.3.1: MIT OR Apache-2.0
- jni-sys 0.4.1: MIT OR Apache-2.0
- jni-sys-macros 0.4.1: MIT OR Apache-2.0
- js-sys 0.3.107: MIT OR Apache-2.0
- libc 0.2.192: MIT OR Apache-2.0
- linux-raw-sys 0.12.1: Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT
- log 0.4.35: MIT OR Apache-2.0
- lopdf 0.36.0: MIT
- md-5 0.10.6: MIT OR Apache-2.0
- memchr 2.8.4: Unlicense OR MIT
- memmap2 0.9.12: MIT OR Apache-2.0
- miniz_oxide 0.8.9: MIT OR Zlib OR Apache-2.0
- miniz_oxide 0.9.1: MIT OR Zlib OR Apache-2.0
- multiversion_no_op 1.0.0: Apache-2.0 OR MIT
- nix 0.32.0: MIT
- nom 8.0.0: MIT
- nom_locate 5.0.0: MIT
- num-traits 0.2.19: MIT OR Apache-2.0
- opaque-debug 0.3.1: MIT OR Apache-2.0
- pin-project-lite 0.2.19: Apache-2.0 OR MIT
- png 0.18.1: MIT OR Apache-2.0
- poly1305 0.8.0: Apache-2.0 OR MIT
- ppv-lite86 0.2.21: MIT OR Apache-2.0
- proc-macro2 1.0.107: MIT OR Apache-2.0
- pulldown-cmark 0.12.2: MIT
- pulldown-cmark-escape 0.11.0: MIT
- quote 1.0.47: MIT OR Apache-2.0
- r-efi 5.3.0: MIT OR Apache-2.0 OR LGPL-2.1-or-later
- r-efi 7.2.0: MIT OR Apache-2.0 OR LGPL-2.1-or-later
- rand 0.9.5: MIT OR Apache-2.0
- rand_chacha 0.9.0: MIT OR Apache-2.0
- rand_core 0.6.4: MIT OR Apache-2.0
- rand_core 0.9.5: MIT OR Apache-2.0
- rangemap 1.10.0: MIT/Apache-2.0
- rars 0.13.6: Apache-2.0
- roxmltree 0.20.0: MIT OR Apache-2.0
- rustix 1.1.7: Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT
- rustversion 1.0.23: MIT OR Apache-2.0
- same-file 1.0.6: Unlicense/MIT
- scopeguard 1.2.0: MIT OR Apache-2.0
- serde 1.0.230: MIT OR Apache-2.0
- serde_core 1.0.230: MIT OR Apache-2.0
- serde_derive 1.0.230: MIT OR Apache-2.0
- serde_json 1.0.157: MIT OR Apache-2.0
- sha1 0.10.7: MIT OR Apache-2.0
- sha2 0.10.9: MIT OR Apache-2.0
- shlex 2.0.1: MIT OR Apache-2.0
- simd-adler32 0.3.10: MIT
- simdutf8 0.1.5: MIT OR Apache-2.0
- slab 0.4.12: MIT
- stringprep 0.1.5: MIT/Apache-2.0
- subtle 2.6.1: BSD-3-Clause
- syn 2.0.119: MIT OR Apache-2.0
- syn 3.0.10: MIT OR Apache-2.0
- thiserror 1.0.69: MIT OR Apache-2.0
- thiserror 2.0.24: MIT OR Apache-2.0
- thiserror-impl 1.0.69: MIT OR Apache-2.0
- thiserror-impl 2.0.24: MIT OR Apache-2.0
- tinyvec 1.13.3: Zlib OR Apache-2.0 OR MIT
- typed-path 0.13.0: MIT OR Apache-2.0
- typenum 1.20.1: MIT OR Apache-2.0
- unicase 2.10.0: MIT OR Apache-2.0
- unicode-bidi 0.3.18: MIT OR Apache-2.0
- unicode-ident 1.0.27: (MIT OR Apache-2.0) AND Unicode-3.0
- unicode-normalization 0.1.26: (MIT OR Apache-2.0) AND Unicode-3.0
- unicode-properties 0.1.5: (MIT OR Apache-2.0) AND Unicode-3.0
- universal-hash 0.5.1: MIT OR Apache-2.0
- version_check 0.9.5: MIT/Apache-2.0
- walkdir 2.5.1: Unlicense/MIT
- wasi 0.11.1+wasi-snapshot-preview1: Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT
- wasip2 1.0.4+wasi-0.2.12: Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT
- wasm-bindgen 0.2.130: MIT OR Apache-2.0
- wasm-bindgen-macro 0.2.130: MIT OR Apache-2.0
- wasm-bindgen-macro-support 0.2.130: MIT OR Apache-2.0
- wasm-bindgen-shared 0.2.130: MIT OR Apache-2.0
- weezl 0.1.12: MIT OR Apache-2.0
- wide 1.8.0: Zlib OR Apache-2.0 OR MIT
- winapi-util 0.1.11: Unlicense OR MIT
- windows-core 0.62.2: MIT OR Apache-2.0
- windows-implement 0.60.2: MIT OR Apache-2.0
- windows-interface 0.59.3: MIT OR Apache-2.0
- windows-link 0.101.0: MIT OR Apache-2.0
- windows-link 0.2.1: MIT OR Apache-2.0
- windows-result 0.4.1: MIT OR Apache-2.0
- windows-strings 0.5.1: MIT OR Apache-2.0
- windows-sys 0.101.0: MIT OR Apache-2.0
- windows-sys 0.45.0: MIT OR Apache-2.0
- windows-sys 0.61.2: MIT OR Apache-2.0
- windows-targets 0.42.2: MIT OR Apache-2.0
- windows_aarch64_gnullvm 0.42.2: MIT OR Apache-2.0
- windows_aarch64_msvc 0.42.2: MIT OR Apache-2.0
- windows_i686_gnu 0.42.2: MIT OR Apache-2.0
- windows_i686_msvc 0.42.2: MIT OR Apache-2.0
- windows_x86_64_gnu 0.42.2: MIT OR Apache-2.0
- windows_x86_64_gnullvm 0.42.2: MIT OR Apache-2.0
- windows_x86_64_msvc 0.42.2: MIT OR Apache-2.0
- wit-bindgen 0.57.1: Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT
- zerocopy 0.8.66: BSD-2-Clause OR Apache-2.0 OR MIT
- zerocopy-derive 0.8.66: BSD-2-Clause OR Apache-2.0 OR MIT
- zeroize 1.9.2: Apache-2.0 OR MIT
- zeroize_derive 1.5.0: Apache-2.0 OR MIT
- zip 9.10.1: MIT
- zlib-rs 0.6.10: Zlib
- zmij 1.0.23: MIT
- zopfli 0.8.4: Apache-2.0
- zune-core 0.5.6: MIT OR Apache-2.0 OR Zlib
- zune-jpeg 0.5.19: MIT OR Apache-2.0 OR Zlib
