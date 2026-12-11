
import { resolve } from "node:path";

const assetsDir = process.env.BTCMONITOR_ASSETS_DIR;

if (!assetsDir) {
    throw new Error(
        "BTCMONITOR_ASSETS_DIR is not set"
    );
}

export default {
    configFile: false,

    build: {
        target: "es2022",

        lib: {
            entry: resolve(
                process.cwd(),
                "src/shared/index.ts"
            ),

            name: "LiquidityMapperFast",

            formats: ["iife"],

            fileName: () => "liquidity-mapper.js"
        },

        outDir: assetsDir,

        emptyOutDir: false,

        sourcemap: false,

        rollupOptions: {
            output: {
                inlineDynamicImports: true
            }
        }
    }
};
