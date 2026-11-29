import { useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import { authContext } from "@/features/auth/authContext";
import { resolveApiErrorMessage } from "@/shared/lib/apiErrors";

function Signup() {
    const [username, setUsername] = useState("");
    const [password, setPassword] = useState("");
    const [isLoading, setIsLoading] = useState(false);
    const [error, setError] = useState<string | null>(null);
    const navigate = useNavigate();

    useEffect(() => {
        let active = true;

        const checkAuth = async () => {
            try {
                if (await authContext.isAuthenticated() && active) {
                    navigate("/");
                }
            } catch {
                // A failed session check should leave the signup form usable.
            }
        };

        void checkAuth();
        return () => {
            active = false;
        };
    }, [navigate]);

    const handleSignup = async (e: React.FormEvent<HTMLFormElement>) => {
        e.preventDefault();
        setError(null);
        setIsLoading(true);

        try {
            await authContext.signup({ username: username.trim(), password });
            navigate("/login", { state: { message: "Account created. Please sign in." } });
        } catch (err) {
            setError(resolveApiErrorMessage(err, "Signup failed. Please try again."));
        } finally {
            setIsLoading(false);
        }
    };

    return (
        <div className="w-full h-[calc(100vh-5rem)] flex items-center justify-center">
            <div className="w-full max-w-md p-4 border shadow-lg">
                <h1 className="text-3xl font-bold mb-8">Signup Page</h1>
                <form onSubmit={handleSignup}>
                    <div className="mb-4 flex flex-row gap-2 items-center">
                        <label htmlFor="username">Username:</label>
                        <input
                            type="text"
                            id="username"
                            value={username}
                            className="p-2 border flex-1"
                            autoComplete="username"
                            required
                            maxLength={100}
                            onChange={(e) => setUsername(e.target.value)}
                        />
                    </div>
                    <div className="mb-4 flex flex-row gap-2 items-center">
                        <label htmlFor="password" className="flex">Password:</label>
                        <input
                            type="password"
                            id="password"
                            value={password}
                            className="p-2 border flex-1"
                            autoComplete="new-password"
                            required
                            onChange={(e) => setPassword(e.target.value)}
                        />
                    </div>
                    {error && (
                        <p role="alert" aria-live="polite" className="mb-4 text-sm text-red-600">
                            {error}
                        </p>
                    )}
                    <button
                        type="submit"
                        disabled={isLoading}
                        className="w-full bg-green-500 text-white font-bold text-xl p-2 disabled:bg-gray-400"
                    >
                        {isLoading ? "Signing up..." : "Signup"}
                    </button>
                </form>
            </div>
        </div>
    );
}

export default Signup;
