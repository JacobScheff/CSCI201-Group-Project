import React from 'react';
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, act, fireEvent, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router-dom';
import App from '../../../frontend/src/App.jsx';
import { FakeWebSocket } from './test/FakeWebSocket.js';

const USER = { id: 1, username: 'tommy', email: 'tommy@usc.edu' };
const response = (status, body) => ({ ok: status >= 200 && status < 300, status, json: async () => body });

function Location() {
  return <div data-testid="location">{useLocation().pathname}</div>;
}

/** Renders the whole app at a path. routes maps "METHOD /api/path" to [status, body]. */
function renderAt(path, { signedIn = false, routes = {} } = {}) {
  if (signedIn) sessionStorage.setItem('rally.session', JSON.stringify({ token: 'test-token', user: USER }));
  const fetch = vi.fn(async (url, options = {}) => {
    const key = `${options.method || 'GET'} ${url}`;
    if (routes[key]) return response(...routes[key]);
    if (key === 'GET /api/auth/me') return response(200, USER);
    return response(200, []);
  });
  vi.stubGlobal('fetch', fetch);
  vi.stubGlobal('WebSocket', FakeWebSocket);
  const view = render(<MemoryRouter initialEntries={[path]}><App /><Location /></MemoryRouter>);
  return { ...view, fetch, user: userEvent.setup() };
}

const location = () => screen.getByTestId('location').textContent;

function gameState(overrides = {}) {
  return {
    code: '123456', title: 'Test quiz', status: 'QUESTION', reason: '', host: false,
    questionIndex: 0, questionCount: 3, serverNow: Date.now(), deadline: Date.now() + 20000,
    leaderboard: [{ id: 'p1', name: 'Traveler', score: 0, rank: 1, connected: true }],
    answerCount: 0, historyId: null, historySaved: false,
    question: {
      text: 'Which planet has the most prominent rings?', type: 'SINGLE', imageUrl: null, timeLimitSec: 20,
      options: [{ id: 11, text: 'Saturn' }, { id: 12, text: 'Mars' }, { id: 13, text: 'Venus' }, { id: 14, text: 'Mercury' }],
    },
    me: { id: 'p1', name: 'Traveler', score: 0, rank: 1, submitted: false, selectedOptionIds: [], points: null },
    ...overrides,
  };
}

/** Opens the player screen for game 123456 and connects its socket. */
function joinGame() {
  sessionStorage.setItem('rally.join.123456', JSON.stringify({ displayName: 'Traveler' }));
  const view = renderAt('/game/123456/player');
  const socket = FakeWebSocket.latest();
  act(() => socket.open());
  const serverSends = message => act(() => socket.receive(message));
  return { ...view, socket, serverSends };
}

beforeEach(() => { FakeWebSocket.instances = []; });

describe('accounts and routing', () => {
  it('AUTH-14: signing out clears the session and returns to the join page', async () => {
    const { user } = renderAt('/', { signedIn: true });
    await user.click(await screen.findByRole('button', { name: 'Sign out' }));
    expect(sessionStorage.getItem('rally.session')).toBeNull();
    expect(location()).toBe('/join');
  });

  it('UI-05: a signed-out visitor who opens /history is sent to sign in', () => {
    renderAt('/history');
    expect(location()).toBe('/login');
  });

  it('UI-04: a wrong password shows the server message and stays on the sign-in page', async () => {
    const { user } = renderAt('/login', {
      routes: { 'POST /api/auth/login': [401, { code: 'BAD_CREDENTIALS', message: 'The email, username, or password is incorrect.' }] },
    });
    await user.type(screen.getByLabelText('Email or username'), 'tommy');
    await user.type(screen.getByLabelText('Password'), 'wrong-password');
    await user.click(screen.getByRole('button', { name: /Sign in/ }));
    expect(await screen.findByRole('alert')).toHaveTextContent('The email, username, or password is incorrect.');
    expect(location()).toBe('/login');
    expect(sessionStorage.getItem('rally.session')).toBeNull();
  });

  it('UI-03: the join form keeps only six digits and opens the player screen', async () => {
    const { user } = renderAt('/join');
    const code = screen.getByLabelText('Game code');
    await user.type(code, '12a3b45678');
    expect(code).toHaveValue('123456');
    await user.type(screen.getByLabelText('Your display name'), 'Traveler');
    await user.click(screen.getByRole('button', { name: /Join the fun/ }));

    expect(location()).toBe('/game/123456/player');
    expect(JSON.parse(sessionStorage.getItem('rally.join.123456'))).toEqual({ displayName: 'Traveler' });
    expect(FakeWebSocket.latest().url).toMatch(/\/ws\/game\/123456$/);
  });
});

describe('quiz editor', () => {
  it('QUIZ-14: saving without a correct answer shows a message and sends nothing', async () => {
    const { user, fetch } = renderAt('/quizzes/new', { signedIn: true });
    await user.type(screen.getByLabelText('Quiz title'), 'CSCI 201 Review');
    await user.type(screen.getByLabelText('Your question'), 'Which collections implement List?');
    for (let i = 1; i <= 4; i++) await user.type(screen.getByLabelText(`Answer choice ${i}`), `Choice ${i}`);
    await user.selectOptions(screen.getByLabelText('Question type'), 'MULTI');
    await user.click(screen.getByRole('button', { name: 'Mark answer 1 as correct' }));
    await user.click(screen.getByRole('button', { name: /Save quiz/ }));

    expect(await screen.findByRole('alert')).toHaveTextContent('Question 1 needs a question, all answer choices, and a correct answer.');
    expect(fetch.mock.calls.some(([url, options]) => url === '/api/quizzes' && options?.method === 'POST')).toBe(false);
  });

  it('disables Save quiz while the save request is pending', async () => {
    const { user, fetch } = renderAt('/quizzes/new', { signedIn: true });
    await user.type(screen.getByLabelText('Quiz title'), 'Save once');
    await user.type(screen.getByLabelText('Your question'), 'Which answer?');
    for (let i = 1; i <= 4; i++) await user.type(screen.getByLabelText(`Answer choice ${i}`), `Choice ${i}`);
    let finish;
    fetch.mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    const save = screen.getByRole('button', { name: /Save quiz/ });
    await user.click(save);
    expect(save).toBeDisabled();
    await user.click(save);
    expect(fetch.mock.calls.filter(([url, options]) => url === '/api/quizzes' && options?.method === 'POST')).toHaveLength(1);
    await act(async () => finish(response(500, { message: 'Try again.' })));
    expect(save).toBeEnabled();
  });

  it('IMG-10: an image over 5 MB is rejected before uploading', async () => {
    const { container, fetch } = renderAt('/quizzes/new', { signedIn: true });
    const input = container.querySelector('input[type="file"]');
    const big = new File(['x'], 'big.png', { type: 'image/png' });
    Object.defineProperty(big, 'size', { value: 6 * 1024 * 1024 });
    fireEvent.change(input, { target: { files: [big] } });

    expect(await screen.findByRole('alert')).toHaveTextContent('Choose an image up to 5 MB.');
    expect(fetch.mock.calls.some(([url]) => url === '/api/images')).toBe(false);
  });
});

describe('live game player screen', () => {
  it('sends JOIN with the saved display name when the socket opens', () => {
    const { socket } = joinGame();
    expect(socket.sent[0]).toEqual({ type: 'JOIN', displayName: 'Traveler' });
  });

  it('UI-06: a SINGLE answer is sent and then shown as locked in', async () => {
    const { socket, serverSends, user } = joinGame();
    serverSends({ type: 'QUESTION', state: gameState() });

    await user.click(screen.getByRole('button', { name: /Saturn/ }));
    await user.click(screen.getByRole('button', { name: /Lock in answer/ }));
    expect(socket.sent.at(-1)).toEqual({ type: 'ANSWER', questionIndex: 0, optionIds: [11] });

    serverSends({ type: 'ANSWER_ACK', accepted: true, state: gameState({ me: { ...gameState().me, submitted: true, selectedOptionIds: [11] } }) });
    expect(screen.getByText('Locked in. Fingers crossed.')).toBeInTheDocument();
  });

  it('keeps an answer pending through other players’ updates until acknowledged', async () => {
    const { socket, serverSends, user } = joinGame();
    serverSends({ type: 'QUESTION', state: gameState() });
    await user.click(screen.getByRole('button', { name: /Mars/ }));
    const submit = screen.getByRole('button', { name: /Lock in answer/ });
    await user.click(submit);
    expect(submit).toBeDisabled();
    serverSends({ type: 'ANSWER_COUNT', state: gameState({ answerCount: 1 }) });
    expect(submit).toBeDisabled();
    expect(screen.getByRole('button', { name: /Saturn/ })).toBeDisabled();
    await user.click(submit);
    expect(socket.sent.filter(message => message.type === 'ANSWER')).toHaveLength(1);
    serverSends({ type: 'ERROR', message: 'Please try again.' });
    expect(submit).toBeEnabled();
  });

  it('tags host reveal clicks with the phase they came from so delayed clicks cannot skip results', async () => {
    const { user } = renderAt('/game/123456/host', { signedIn: true });
    const socket = FakeWebSocket.latest();
    act(() => socket.open());
    act(() => socket.receive({ type: 'QUESTION', state: gameState({ me: null, host: true }) }));
    await user.click(screen.getByRole('button', { name: /Reveal answers/ }));
    expect(socket.sent.at(-1)).toEqual({ type: 'NEXT', questionIndex: 0, expectedStatus: 'QUESTION' });
  });

  it('UI-07: MULTI answers toggle on and off before being sent', async () => {
    const { socket, serverSends, user } = joinGame();
    const multi = gameState({ question: { ...gameState().question, type: 'MULTI', text: 'Which are mammals?',
      options: [{ id: 21, text: 'Dolphin' }, { id: 22, text: 'Bat' }, { id: 23, text: 'Shark' }, { id: 24, text: 'Penguin' }] } });
    serverSends({ type: 'QUESTION', state: multi });

    await user.click(screen.getByRole('button', { name: /Dolphin/ }));
    await user.click(screen.getByRole('button', { name: /Bat/ }));
    await user.click(screen.getByRole('button', { name: /Dolphin/ }));
    await user.click(screen.getByRole('button', { name: /Lock in 1 answers/ }));
    expect(socket.sent.at(-1)).toEqual({ type: 'ANSWER', questionIndex: 0, optionIds: [22] });
  });

  it('UI-08: the reveal highlights the correct answer and shows the points earned', () => {
    const { serverSends } = joinGame();
    serverSends({ type: 'REVEAL', state: gameState({
      status: 'REVEAL', correctOptionIds: [11],
      me: { id: 'p1', name: 'Traveler', score: 750, rank: 1, submitted: true, selectedOptionIds: [11], points: 750 },
    }) });
    expect(screen.getByText('+750')).toBeInTheDocument();
    expect(screen.getByRole('status')).toHaveTextContent('Correct answer!');
    expect(screen.queryByText('Incorrect answer')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: /Saturn/ })).toHaveClass('answer-correct');
    expect(screen.getByRole('button', { name: /Mars/ })).toHaveClass('answer-wrong');
  });

  it('shows a submitted wrong answer with an X and explains the unchanged score', async () => {
    const { serverSends, user } = joinGame();
    serverSends({ type: 'QUESTION', state: gameState() });
    await user.click(screen.getByRole('button', { name: /Mars/ }));
    await user.click(screen.getByRole('button', { name: /Lock in answer/ }));
    const reveal = gameState({ status: 'REVEAL', correctOptionIds: [11],
      me: { ...gameState().me, submitted: true, selectedOptionIds: [12], points: 0, score: 750 } });
    serverSends({ type: 'REVEAL', state: reveal });

    const wrong = screen.getByRole('button', { name: /Mars/ });
    expect(wrong).toHaveClass('answer-incorrect');
    expect(wrong).toHaveTextContent('Your answer · Incorrect');
    expect(wrong.querySelector('.lucide-circle-x')).toBeInTheDocument();
    expect(wrong.querySelector('.lucide-circle-check-big')).toBeNull();
    expect(screen.getByRole('status')).toHaveTextContent('Incorrect answer');
    expect(screen.getByRole('status')).toHaveTextContent('+0 points this round');
    expect(screen.getByRole('status')).toHaveTextContent('Your score stays at 750 points.');
    expect(screen.getByRole('button', { name: /Saturn/ })).toHaveTextContent('Correct answer');

    // A second wrong round must create fresh animation elements, even with reused option IDs.
    const firstFeedback = screen.getByRole('status');
    serverSends({ type: 'QUESTION', state: gameState({ questionIndex: 1 }) });
    expect(screen.queryByRole('status')).not.toBeInTheDocument();
    serverSends({ type: 'REVEAL', state: { ...reveal, questionIndex: 1 } });
    expect(screen.getByRole('status')).not.toBe(firstFeedback);
    expect(screen.getByRole('button', { name: /Mars/ })).not.toBe(wrong);
  });

  it('does not call an unsubmitted local selection an incorrect answer', async () => {
    const { serverSends, user } = joinGame();
    serverSends({ type: 'QUESTION', state: gameState() });
    await user.click(screen.getByRole('button', { name: /Mars/ }));
    serverSends({ type: 'REVEAL', state: gameState({ status: 'REVEAL', correctOptionIds: [11],
      me: { ...gameState().me, points: 0 } }) });
    expect(screen.getByRole('status')).toHaveTextContent('No answer submitted');
    expect(screen.getByRole('status')).toHaveTextContent('+0 points this round');
    expect(screen.getByRole('button', { name: /Mars/ })).not.toHaveClass('selected', 'answer-incorrect');
    expect(screen.queryByText('Your answer · Incorrect')).not.toBeInTheDocument();
  });

  it.each([{ selectedOptionIds: [11] }, { selectedOptionIds: [11, 12, 13] }])('explains exact-match multi-select scoring for $selectedOptionIds', ({ selectedOptionIds }) => {
    const { serverSends } = joinGame();
    serverSends({ type: 'REVEAL', state: gameState({ status: 'REVEAL', correctOptionIds: [11, 12],
      question: { ...gameState().question, type: 'MULTI' },
      me: { ...gameState().me, submitted: true, selectedOptionIds, points: 0 } }) });
    expect(screen.getByRole('status')).toHaveTextContent('Incorrect answer');
    expect(screen.getByRole('status')).toHaveTextContent('Select all correct answers and no others to earn points.');
    expect(screen.getByRole('button', { name: /Mars/ })).toHaveClass('answer-correct');
  });

  it('keeps the host reveal focused on the room results', () => {
    renderAt('/game/123456/host', { signedIn: true });
    const socket = FakeWebSocket.latest();
    act(() => socket.open());
    act(() => socket.receive({ type: 'REVEAL', state: gameState({ status: 'REVEAL', correctOptionIds: [11], me: null, host: true }) }));
    expect(screen.getByText('Here’s how things stand.')).toBeInTheDocument();
    expect(screen.queryByText('Incorrect answer')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: /Next question/ })).toBeInTheDocument();
  });

  it('TIME-12: the reveal counts down to the next question on the server clock', async () => {
    const { container, serverSends } = joinGame();
    const serverNow = Date.now() - 3000; // the browser clock runs 3 seconds fast
    serverSends({ type: 'REVEAL', state: gameState({
      status: 'REVEAL', correctOptionIds: [11], serverNow, nextAt: serverNow + 6000, revealMs: 8000,
      me: { id: 'p1', name: 'Traveler', score: 750, rank: 1, submitted: true, selectedOptionIds: [11], points: 750 },
    }) });
    expect(await screen.findByText('Next question in 6s.')).toBeInTheDocument();
    expect(container.querySelector('.timer-track > div').style.width).toBe('75%');
  });

  it('TIME-13: the last reveal counts down to the final results, then waits for the server', async () => {
    const { serverSends } = joinGame();
    const serverNow = Date.now();
    const reveal = nextAt => ({ type: 'REVEAL', state: gameState({
      status: 'REVEAL', questionIndex: 2, correctOptionIds: [11], serverNow, nextAt, revealMs: 8000,
      me: { id: 'p1', name: 'Traveler', score: 0, rank: 1, submitted: false, selectedOptionIds: [], points: 0 },
    }) });
    serverSends(reveal(serverNow + 5000));
    expect(await screen.findByText('Final results in 5s.')).toBeInTheDocument();
    serverSends(reveal(serverNow - 100));
    expect(await screen.findByText('Here it comes…')).toBeInTheDocument();
  });

  it('UI-09: a server ERROR message is shown to the player', () => {
    const { serverSends } = joinGame();
    serverSends({ type: 'ERROR', code: 'NAME_TAKEN', message: 'That display name is already in this game.' });
    expect(screen.getByRole('alert')).toHaveTextContent('That display name is already in this game.');
  });

  it('TIME-07: the countdown uses the server clock, not the browser clock', async () => {
    const { serverSends } = joinGame();
    const serverNow = Date.now() - 3000; // the browser clock runs 3 seconds fast
    serverSends({ type: 'QUESTION', state: gameState({ serverNow, deadline: serverNow + 10000 }) });
    // After the first 100 ms clock tick the countdown reads 10 s; a browser-clock bug would show 7 s.
    expect(await screen.findByText('10s')).toBeInTheDocument();
  });

  it('RANK-07: the final screen shows a top-3 podium, top-5 standings, and the player\'s own rank', () => {
    const { container, serverSends } = joinGame();
    const leaderboard = Array.from({ length: 7 }, (_, i) => ({ id: `p${i + 1}`, name: `Player ${i + 1}`, score: 700 - i * 100, rank: i + 1, connected: true }));
    serverSends({ type: 'GAME_OVER', state: gameState({
      status: 'COMPLETED', leaderboard, historySaved: true,
      me: { id: 'p7', name: 'Player 7', score: 100, rank: 7, submitted: false, selectedOptionIds: [], points: 0 },
    }) });
    expect(container.querySelectorAll('.podium-place')).toHaveLength(3);
    expect(container.querySelectorAll('.final-results .leaderboard-row')).toHaveLength(5);
    expect(container.querySelector('.your-result')).toHaveTextContent('You finished #7 with 100 points.');
  });

  it('DISC-08: a dropped connection offers to rejoin and warns guests about their score', async () => {
    const { socket, serverSends } = joinGame();
    serverSends({ type: 'QUESTION', state: gameState() });
    act(() => socket.drop());
    expect(screen.getByRole('button', { name: /Rejoin game/ })).toBeInTheDocument();
    expect(screen.getByText(/Rejoining as a guest starts you at zero/)).toBeInTheDocument();
  });
});
