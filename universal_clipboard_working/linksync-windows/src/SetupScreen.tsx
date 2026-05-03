import { useState, useEffect } from "react";
import { invoke } from "@tauri-apps/api/core";
import { QRCodeSVG } from "qrcode.react";
import { motion } from "framer-motion";
import { Smartphone, ShieldCheck, RefreshCw, Laptop, CheckCircle2 } from "lucide-react";

interface QrPayload {
    device_id: string;
    device_name: string;
    public_key: string;
    tls_fingerprint: string;
    pairing_token: string;
    expires_at: number;
}

export default function SetupScreen({ onComplete }: { onComplete: () => void }) {
    const [qrData, setQrData] = useState<string | null>(null);
    const [expiresAt, setExpiresAt] = useState<number>(0);
    const [timeLeft, setTimeLeft] = useState<number>(0);
    const [loading, setLoading] = useState(true);
    const [status, setStatus] = useState<"idle" | "pairing" | "success">("idle");

    const refreshQr = async () => {
        setLoading(true);
        try {
            const payloadStr: string = await invoke("get_pairing_qr");
            const payload: QrPayload = JSON.parse(payloadStr);
            setQrData(payloadStr);
            setExpiresAt(payload.expires_at);
        } catch (e) {
            console.error("Failed to get QR:", e);
        } finally {
            setLoading(false);
        }
    };

    useEffect(() => {
        refreshQr();

        // Check if pairing completed
        let isStopped = false;
        const checkInterval = setInterval(async () => {
            if (isStopped) return;
            try {
                const devices: any[] = await invoke("get_trusted_devices");
                if (devices.length > 0 && !isStopped) {
                    setStatus("success");
                    isStopped = true;
                    setTimeout(onComplete, 2000);
                }
            } catch (e) {
                console.error("Polling trusted devices failed:", e);
            }
        }, 2000);

        return () => {
            isStopped = true;
            clearInterval(checkInterval);
        };
    }, [onComplete]);

    useEffect(() => {
        if (expiresAt === 0) return;

        const timer = setInterval(() => {
            const now = Math.floor(Date.now() / 1000);
            const remaining = expiresAt - now;
            if (remaining <= 0) {
                refreshQr();
            } else {
                setTimeLeft(remaining);
            }
        }, 1000);

        return () => clearInterval(timer);
    }, [expiresAt]);

    return (
        <div className="min-h-screen bg-slate-950 text-white flex flex-col items-center justify-center p-8 overflow-hidden font-sans">
            <motion.div
                initial={{ opacity: 0, y: 20 }}
                animate={{ opacity: 1, y: 0 }}
                className="max-w-md w-full text-center space-y-8"
            >
                <div className="flex justify-center space-x-4 items-center mb-4">
                    <div className="p-3 bg-blue-600/20 rounded-2xl border border-blue-500/30">
                        <Laptop className="w-8 h-8 text-blue-400" />
                    </div>
                    <div className="h-px w-8 bg-gradient-to-r from-blue-500/50 to-purple-500/50" />
                    <div className="p-3 bg-purple-600/20 rounded-2xl border border-purple-500/30">
                        <Smartphone className="w-8 h-8 text-purple-400" />
                    </div>
                </div>

                <div>
                    <h1 className="text-4xl font-bold tracking-tight mb-2 bg-gradient-to-r from-white to-slate-400 bg-clip-text text-transparent">
                        LinkSync Setup
                    </h1>
                    <p className="text-slate-400 secondary-font">
                        Pair your Android phone to start syncing.
                    </p>
                </div>

                <div className="relative group">
                    <motion.div
                        layout
                        className="bg-white p-6 rounded-[2.5rem] shadow-2xl relative z-10 mx-auto w-fit transition-transform group-hover:scale-105"
                    >
                        {loading ? (
                            <div className="w-64 h-64 flex items-center justify-center text-slate-900">
                                <RefreshCw className="w-12 h-12 animate-spin text-blue-600" />
                            </div>
                        ) : status === "success" ? (
                            <motion.div
                                initial={{ scale: 0 }}
                                animate={{ scale: 1 }}
                                className="w-64 h-64 flex flex-col items-center justify-center text-green-600 space-y-4"
                            >
                                <CheckCircle2 className="w-20 h-20" />
                                <span className="font-bold text-xl uppercase tracking-widest text-slate-800">Paired!</span>
                            </motion.div>
                        ) : (
                            <div className="relative">
                                {qrData ? (
                                    <>
                                        <QRCodeSVG
                                            value={qrData}
                                            size={256}
                                            level="H"
                                            includeMargin={false}
                                            className="rounded-lg"
                                        />
                                        <div className="absolute inset-0 flex items-center justify-center opacity-0 group-hover:opacity-100 transition-opacity bg-white/10 backdrop-blur-sm rounded-lg pointer-events-none">
                                            <ShieldCheck className="w-12 h-12 text-blue-600 drop-shadow-lg" />
                                        </div>
                                    </>
                                ) : (
                                    <div className="w-64 h-64 flex flex-col items-center justify-center text-red-500 space-y-2">
                                        <p className="font-bold">QR Load Failed</p>
                                        <button onClick={refreshQr} className="text-xs underline">Retry</button>
                                    </div>
                                )}
                            </div>
                        )}
                    </motion.div>

                    {/* Background Glows */}
                    <div className="absolute top-1/2 left-1/2 -translate-x-1/2 -translate-y-1/2 w-80 h-80 bg-blue-600/20 rounded-full blur-[80px] -z-10" />
                    <div className="absolute top-1/2 left-1/2 -translate-x-1/2 -translate-y-1/2 w-64 h-64 bg-purple-600/20 rounded-full blur-[60px] -z-10 animate-pulse" />
                </div>

                <div className="flex flex-col items-center space-y-4">
                    <div className="flex items-center space-x-2 text-sm font-medium">
                        <span className="flex h-2 w-2 rounded-full bg-blue-500 animate-pulse" />
                        <span className="text-slate-300">Scanning for devices...</span>
                    </div>

                    <div className="text-xs text-slate-500 uppercase tracking-widest flex items-center space-x-4">
                        <div className="flex items-center space-x-1">
                            <RefreshCw className="w-3 h-3" />
                            <span>Regenerates in {timeLeft}s</span>
                        </div>
                        <button
                            onClick={refreshQr}
                            className="hover:text-white transition-colors underline underline-offset-4"
                        >
                            Manual Refresh
                        </button>
                    </div>
                </div>

                <div className="grid grid-cols-2 gap-4 text-left">
                    <div className="p-4 rounded-2xl bg-slate-900/50 border border-white/5 space-y-1">
                        <p className="text-[10px] text-slate-500 uppercase tracking-tighter font-bold">Encrypted</p>
                        <p className="text-xs text-slate-300">XChaCha20-Poly1305</p>
                    </div>
                    <div className="p-4 rounded-2xl bg-slate-900/50 border border-white/5 space-y-1">
                        <p className="text-[10px] text-slate-500 uppercase tracking-tighter font-bold">Identity</p>
                        <p className="text-xs text-slate-300">Ed25519 Verified</p>
                    </div>
                </div>
            </motion.div>
        </div>
    );
}
